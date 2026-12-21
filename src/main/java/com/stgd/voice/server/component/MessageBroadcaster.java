package com.stgd.voice.server.component;

import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.stgd.voice.config.ServerConfig;
import com.stgd.voice.model.entity.Room;
import com.stgd.voice.util.JsonUtil;
import io.netty.channel.Channel;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 房间消息与房间状态广播中心：
 *   - 专用广播线程池 + 合并窗口调度器（roomList / roomUsers 合并窗口见 server.broadcast.merge-window-ms）；
 *   - 房间聊天消息、系统提示、WebRTC 信令的双协议（TCP + WebSocket）推送；
 *   - 房间列表 / 房间-用户树的快照构建与广播（全量仅用于低频路径，单连接快照用于握手与主动查询）。
 * 底层连接注册与 WS 编码/慢客户端队列分别由 TcpConnectionManager、WsChannelManager 负责。
 */
@Component
public class MessageBroadcaster {

	/**
	 * 专用线程池：负责所有房间消息/广播的异步推送，参数由 application.yml 的 server.broadcast.* 配置。
	 * 不阻塞业务线程，避免一条消息推送给 N 个用户时整个系统卡住。
	 * <p>
	 * 关键配置：
	 *   - 有界队列：server.broadcast.queue-capacity 个待推送任务，超过后触发拒绝策略（防止 OOM）
	 *   - CallerRunsPolicy：队列满时由提交线程自己执行（自然反压，不丢消息）
	 *   - 固定核心线程数：server.broadcast.thread-pool-size
	 */
	@Resource
	private ServerConfig serverConfig;

	/**
	 * 实例级广播线程池：随 MessageBroadcaster 单例创建，不再作为 static 全局状态。
	 */
	private ExecutorService broadcastExecutor;

	private ScheduledExecutorService broadcastScheduler;

	/** 房间状态广播合并窗口（毫秒）：窗口内多次触发只推送一次 */
	private long broadcastMergeWindowMs;

	private final AtomicBoolean roomListPending = new AtomicBoolean(false);
	private final AtomicBoolean roomUsersPending = new AtomicBoolean(false);

	@Resource
	private RoomManager roomManager;

	/** 根据配置初始化广播线程池与合并窗口调度器 */
	@PostConstruct
	public void init() {
		ServerConfig.Broadcast config = serverConfig.getBroadcast();
		int poolSize = config.getThreadPoolSize();
		broadcastMergeWindowMs = config.getMergeWindowMs();
		broadcastExecutor = new ThreadPoolExecutor(
				poolSize,
				poolSize,
				0L, TimeUnit.MILLISECONDS,
				new LinkedBlockingQueue<>(config.getQueueCapacity()),
				new ThreadFactory() {
					private final AtomicInteger counter = new AtomicInteger(0);
					@Override
					public Thread newThread(Runnable r) {
						Thread t = new Thread(r, "broadcast-" + counter.incrementAndGet());
						t.setDaemon(true);
						return t;
					}
				},
				new ThreadPoolExecutor.CallerRunsPolicy()
		);
		broadcastScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "broadcast-scheduler");
			t.setDaemon(true);
			return t;
		});
	}

	@Resource
	private TcpConnectionManager tcpConnectionManager;

	@Resource
	private WsChannelManager wsChannelManager;

	@Resource
	private WsSessionManager wsSessionManager;

	/**
	 * 优雅关停：先停止接收新任务，再等待在途广播发送完成；
	 * 超时仍未结束才强制中断，避免关停时丢消息或线程泄漏。
	 */
	@PreDestroy
	public void shutdown() {
		long timeoutSeconds = serverConfig.getBroadcast().getShutdownTimeoutSeconds();
		// 1. 先停调度器：让合并窗口内已排队的任务执行完，它们会把手上的广播交给线程池
		if (broadcastScheduler != null) {
			broadcastScheduler.shutdown();
			try {
				if (!broadcastScheduler.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
					broadcastScheduler.shutdownNow();
				}
			} catch (InterruptedException e) {
				broadcastScheduler.shutdownNow();
				Thread.currentThread().interrupt();
				return;
			}
		}
		// 2. 再停线程池：不再接收新任务，等待在途推送全部发出
		if (broadcastExecutor != null) {
			broadcastExecutor.shutdown();
			try {
				if (!broadcastExecutor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
					broadcastExecutor.shutdownNow();
				}
			} catch (InterruptedException e) {
				broadcastExecutor.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
	}

	/** 提交广播任务；返回 false 表示容器正在关停、任务已被丢弃 */
	private boolean submitBroadcast(Runnable task) {
		if (broadcastExecutor == null || broadcastExecutor.isShutdown()) return false;
		try {
			broadcastExecutor.submit(task);
			return true;
		} catch (RejectedExecutionException ignore) {
			// 并发关停窗口内被拒绝，直接丢弃
			return false;
		}
	}

	/** 延迟调度合并广播；容器关停后不再接受新调度 */
	private void scheduleBroadcast(Runnable task) {
		if (broadcastScheduler == null || broadcastScheduler.isShutdown()) return;
		try {
			broadcastScheduler.schedule(task, broadcastMergeWindowMs, TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException ignore) {
			// 并发关停窗口内被拒绝，直接丢弃
		}
	}

	// ==================== 房间消息/系统提示/信令推送（TCP + WebSocket） ====================

	/**
	 * 向房间内所有成员发送一条聊天消息（TCP 与 WebSocket 双通道）。
	 * - TCP 客户端收到: [userName]: payload
	 * - WebSocket 客户端收到: {"type":"room","roomId":...,"wsId":...,"userName":"...","payload":"...","timestamp":...}
	 * senderWsId 为发送者的 wsId；TCP 客户端发送时传 null。
	 */
	public void publishRoomMessage(Integer roomId, String userName, String payload) {
		publishRoomMessageToAll(roomId, userName, payload, null);
	}

	public void publishRoomMessageWs(Integer roomId, String userName, String payload, String wsId) {
		publishRoomMessageToAll(roomId, userName, payload, wsId);
	}

	/** 同一条房间消息同时推送给房间内的 TCP 与 WebSocket 成员 */
	private void publishRoomMessageToAll(Integer roomId, String userName, String payload, String senderWsId) {
		if (roomId == null) return;
		Room room = roomManager.findRoomById(roomId);
		if (room == null) return;

		String safeName = (userName == null) ? "未知" : userName;
		String safePayload = (payload == null) ? "" : payload;
		String tcpText = "[" + safeName + "]: " + safePayload + "\n";

		Map<String, Object> wsJson = JsonUtil.newMap();
		wsJson.put("type", "room");
		wsJson.put("roomId", roomId);
		wsJson.put("wsId", senderWsId);
		wsJson.put("userName", safeName);
		wsJson.put("payload", safePayload);
		wsJson.put("timestamp", System.currentTimeMillis());
		String wsText = JsonUtil.toJson(wsJson);

		dispatchToRoomMembers(room, tcpText, wsText, null);
	}

	/**
	 * 向房间内所有成员推送一条消息（TCP 与 WebSocket 双通道）：
	 * - TCP 成员：直接写出 tcpText
	 * - WebSocket 成员：wsText 整条只编码一次，多成员共享同一 ByteBuf
	 * excludeId 为需要跳过的成员 id（wsId 或 TCP channelId），传 null 表示不跳过。
	 */
	private void dispatchToRoomMembers(Room room, String tcpText, String wsText, String excludeId) {
		if (room == null) return;
		Set<String> memberIds = room.getUserChannelIdSet();
		if (memberIds == null) return;
		for (String idStr : memberIds) {
			if (StringUtils.equals(excludeId, idStr)) continue;
			Channel channel = tcpConnectionManager.getChannelByChannelId(idStr);
			if (channel != null && channel.isActive()) {
				channel.writeAndFlush(tcpText);
			}
		}
		// WebSocket 成员：整条消息只编码一次，多成员共享；非 WS 成员（TCP）自动跳过
		wsChannelManager.broadcastEncodedText(memberIds, wsText, excludeId);
	}

	/**
	 * 向房间内的 TCP 与 WebSocket 成员推送系统提示（如 xxx 加入/离开了房间）。
	 * - TCP 客户端收到: [系统]: text
	 * - WebSocket 客户端收到: {"type":"system","payload":"...","timestamp":...}
	 * excludeId 为触发提示的成员 id（wsId 或 TCP channelId），不为空时不发给该成员。
	 */
	public void publishRoomSystemWs(Integer roomId, String text, String excludeId) {
		if (roomId == null || text == null) return;
		Room room = roomManager.findRoomById(roomId);
		if (room == null) return;

		Map<String, Object> wsJson = JsonUtil.newMap();
		wsJson.put("type", "system");
		wsJson.put("payload", text);
		wsJson.put("timestamp", System.currentTimeMillis());
		String wsText = JsonUtil.toJson(wsJson);
		String tcpText = "[系统]: " + text + "\n";

		dispatchToRoomMembers(room, tcpText, wsText, excludeId);
	}

	/**
	 * 向指定成员集合异步推送一条系统提示（WebSocket JSON）。
	 * 用于房间解散等定向通知场景（消息体仅含 type/payload，与原实现保持一致）。
	 */
	public void publishSystemToMembersAsync(Collection<String> memberIds, String text) {
		if (memberIds == null || memberIds.isEmpty() || text == null) return;
		submitBroadcast(() -> {
			Map<String, Object> msg = JsonUtil.newMap();
			msg.put("type", "system");
			msg.put("payload", text);
			wsChannelManager.broadcastEncodedText(memberIds, JsonUtil.toJson(msg), null);
		});
	}

	/**
	 * WebRTC 信令转发：将 forwardText 发送到房间内其他成员。
	 * 若 targetUserId 不为空，则只发送到目标用户（点对点）；否则发送到房间内除 sourceWsId 外的所有人
	 * （房间广播时整条只编码一次）。
	 */
	public void publishRoomWebRtcWs(Integer roomId, String sourceWsId, String targetUserId, String forwardText) {
		if (roomId == null || forwardText == null) return;
		Room room = roomManager.findRoomById(roomId);
		if (room == null) return;
		if (sourceWsId == null) return;

		boolean hasTarget = targetUserId != null && !targetUserId.trim().isEmpty();
		if (hasTarget) {
			// 点对点转发：仅发给目标用户
			if (!StringUtils.equals(sourceWsId, targetUserId)) {
				wsChannelManager.sendToWs(targetUserId, forwardText);
			}
			return;
		}
		// 房间内广播：除发送者外的所有 WebSocket 成员共享一次编码
		wsChannelManager.broadcastEncodedText(room.getUserChannelIdSet(), forwardText, sourceWsId);
	}

	// ==================== 房间内用户广播（roomUsers / userJoined / userLeft / userRenamed） ====================

	/**
	 * 向所有已登录的 WebSocket 客户端广播全量 "房间-用户"信息。
	 * 结构：
	 *   {
	 *     type: 'roomUsers',
	 *     rooms: [
	 *       { id, name, userNum, users: [{ userId, userName }, ...] },
	 *       ...
	 *     ]
	 *   }
	 */
	public void broadcastAllRoomUsers() {
		// 合并窗口内的多次触发，避免进出房/断线密集时重复构建与推送全量用户树
		if (!roomUsersPending.compareAndSet(false, true)) return;
		scheduleBroadcast(() -> {
			roomUsersPending.set(false);
			doBroadcastAllRoomUsers();
		});
	}

	private void doBroadcastAllRoomUsers() {
		if (wsChannelManager.isEmpty()) return;
		wsChannelManager.broadcastToAllWs(buildAllRoomUsersJson());
	}

	/** 构建房间的公共字段（id/name/hasPassword/userNum），供 roomList 与 roomUsers 复用 */
	private Map<String, Object> buildRoomBaseJson(Room room) {
		Map<String, Object> rj = JsonUtil.newMap();
		rj.put("id", room.getId());
		rj.put("name", room.getName());
		if (StringUtils.isNotBlank(room.getPassword())) {
			rj.put("hasPassword", "1");
		} else {
			rj.put("hasPassword", "0");
		}
		rj.put("userNum", room.getUserNum() == null ? 0 : room.getUserNum());
		return rj;
	}

	private String buildAllRoomUsersJson() {
		Map<String, Object> root = JsonUtil.newMap();
		root.put("type", "roomUsers");
		List<Map<String, Object>> roomArr = new ArrayList<>();
		for (Room room : roomManager.getAllRoom()) {
			if (room == null) continue;
			Map<String, Object> rj = buildRoomBaseJson(room);
			List<Map<String, Object>> userArr = new ArrayList<>();
			Set<String> ids = room.getUserChannelIdSet();
			if (ids != null) {
				for (String idStr : ids) {
					String un = wsSessionManager.getUserName(idStr);
					if (un == null) continue;
					Map<String, Object> uj = JsonUtil.newMap();
					uj.put("userId", idStr);
					uj.put("userName", un);
					userArr.add(uj);
				}
			}
			rj.put("users", userArr);
			roomArr.add(rj);
		}
		root.put("rooms", roomArr);
		return JsonUtil.toJson(root);
	}

	/** 向所有已登录 WebSocket 客户端广播：某用户加入了某房间 */
	public void broadcastUserJoined(Integer roomId, String userId, String userName) {
		if (roomId == null || userId == null) return;
		Map<String, Object> msg = JsonUtil.newMap();
		msg.put("type", "userJoined");
		msg.put("roomId", roomId);
		msg.put("userId", userId);
		msg.put("userName", userName);
		wsChannelManager.broadcastToAllWs(JsonUtil.toJson(msg));
	}

	/** 向所有已登录 WebSocket 客户端广播：某用户离开了某房间 */
	public void broadcastUserLeft(Integer roomId, String userId, String userName) {
		if (roomId == null || userId == null) return;
		Map<String, Object> msg = JsonUtil.newMap();
		msg.put("type", "userLeft");
		msg.put("roomId", roomId);
		msg.put("userId", userId);
		msg.put("userName", userName);
		wsChannelManager.broadcastToAllWs(JsonUtil.toJson(msg));
	}

	/** 向所有已登录 WebSocket 客户端广播：某用户修改了昵称（客户端就地更新房间用户列表，无需全量快照） */
	public void broadcastUserRenamed(Integer roomId, String userId, String userName) {
		if (roomId == null || userId == null) return;
		Map<String, Object> msg = JsonUtil.newMap();
		msg.put("type", "userRenamed");
		msg.put("roomId", roomId);
		msg.put("userId", userId);
		msg.put("userName", userName);
		wsChannelManager.broadcastToAllWs(JsonUtil.toJson(msg));
	}

	/** WebSocket 私聊：从一个 WebSocket 客户端发给另一个 WebSocket 客户端 */
	public void sendWsPrivate(String sourceWsId, String targetId, String payload) {
		if (sourceWsId == null || targetId == null) return;
		String sourceName = wsSessionManager.getUserName(sourceWsId);

		Map<String, Object> json = JsonUtil.newMap();
		json.put("type", "private");
		json.put("fromUserName", sourceName == null ? "未知" : sourceName);
		json.put("fromUserId", sourceWsId);
		json.put("payload", payload);
		json.put("timestamp", System.currentTimeMillis());
		// 一次会话查找同时完成在线判断与发送；返回 false 表示目标已下线
		if (wsChannelManager.sendToWs(targetId, JsonUtil.toJson(json))) return;

		// 对方不存在，告知发送方
		wsChannelManager.sendWsOne(sourceWsId, "{\"type\":\"system\",\"payload\":\"对方已下线\"}");
	}

	/**
	 * 向所有 WebSocket 客户端广播房间列表（房间增删改时调用）。
	 * 结构：
	 *   {
	 *     type: 'roomList',
	 *     rooms: [
	 *       { id, name, password, userNum },
	 *       ...
	 *     ]
	 *   }
	 */
	public void broadcastRoomList() {
		// 合并窗口内的多次触发，避免增删改房的连环调用重复构建与推送
		if (!roomListPending.compareAndSet(false, true)) return;
		scheduleBroadcast(() -> {
			roomListPending.set(false);
			doBroadcastRoomList();
		});
	}

	private void doBroadcastRoomList() {
		if (wsChannelManager.isEmpty()) return;
		// 整条文本只编码一次，所有连接共享；同一连接的帧顺序由 EventLoop 串行写保证
		wsChannelManager.broadcastToAllWs(buildRoomListJson());
	}

	private String buildRoomListJson() {
		Map<String, Object> root = JsonUtil.newMap();
		root.put("type", "roomList");
		List<Map<String, Object>> roomArr = new ArrayList<>();
		for (Room room : roomManager.getAllRoom()) {
			if (room == null) continue;
			roomArr.add(buildRoomBaseJson(room));
		}
		root.put("rooms", roomArr);
		return JsonUtil.toJson(root);
	}

	/** 向单个 WebSocket 客户端发送一次全量房间状态（握手时使用，避免向全员广播） */
	public void sendRoomStateToOne(String wsId) {
		if (!wsChannelManager.contains(wsId)) return;
		wsChannelManager.sendWsOne(wsId, buildRoomListJson());
		wsChannelManager.sendWsOne(wsId, buildAllRoomUsersJson());
	}

	/** 向单个客户端补发一次房间-用户快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomUsersToOne(String wsId) {
		if (!wsChannelManager.contains(wsId)) return;
		wsChannelManager.sendWsOne(wsId, buildAllRoomUsersJson());
	}

	/** 向单个客户端补发一次房间列表快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomListToOne(String wsId) {
		if (!wsChannelManager.contains(wsId)) return;
		wsChannelManager.sendWsOne(wsId, buildRoomListJson());
	}
}
