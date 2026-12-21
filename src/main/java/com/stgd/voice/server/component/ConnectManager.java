package com.stgd.voice.server.component;

import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.stgd.voice.mapper.RoomMapper;
import com.stgd.voice.model.entity.Room;
import com.stgd.voice.model.entity.User;
import com.stgd.voice.util.JsonUtil;
import com.stgd.voice.ws.SystemLogPublisher;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelId;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Hzzz
 * 统一的连接/用户/房间管理中心，同时支持 Netty TCP 客户端和 WebSocket 浏览器客户端。
 */
@Component
public class ConnectManager {

	/**
	 * 专用线程池：负责所有房间消息/广播的异步推送。
	 * 不阻塞业务线程，避免一条消息推送给 N 个用户时整个系统卡住。
	 * <p>
	 * 关键配置：
	 *   - 有界队列：最大 10000 个待推送任务，超过后触发拒绝策略（防止 OOM）
	 *   - CallerRunsPolicy：队列满时由提交线程自己执行（自然反压，不丢消息）
	 *   - 固定核心线程数：Math.max(2, CPU/2)，IO 密集型不需要太多线程
	 */
	public static final int BROADCAST_THREAD_POOL_SIZE = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
	private static final int BROADCAST_QUEUE_CAPACITY = 10000;

	/**
	 * 实例级广播线程池：随 ConnectManager 单例创建，不再作为 static 全局状态。
	 */
	private final ExecutorService broadcastExecutor = new ThreadPoolExecutor(
			BROADCAST_THREAD_POOL_SIZE,
			BROADCAST_THREAD_POOL_SIZE,
			0L, TimeUnit.MILLISECONDS,
			new LinkedBlockingQueue<>(BROADCAST_QUEUE_CAPACITY),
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

	/** 优雅关停时等待在途推送完成的超时时间（秒） */
	private static final long SHUTDOWN_TIMEOUT_SECONDS = 5L;

	/** 房间状态广播合并窗口（毫秒）：窗口内多次触发只推送一次 */
	private static final long BROADCAST_MERGE_WINDOW_MS = 150L;

	/**
	 * 每个 WebSocket 连接慢客户端待发队列的容量。
	 * 仅当连接写缓冲超过高水位（isWritable()==false）时消息才进入该队列；
	 * 队列满后丢弃最旧的消息，优先保证最新的房间状态/聊天消息送达。
	 */
	private static final int WS_QUEUE_CAPACITY = 256;

	private final ScheduledExecutorService broadcastScheduler =
		Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "broadcast-scheduler");
			t.setDaemon(true);
			return t;
		});

	private final AtomicBoolean roomListPending = new AtomicBoolean(false);
	private final AtomicBoolean roomUsersPending = new AtomicBoolean(false);

	// ============ Netty TCP 客户端 ============
	private final ChannelGroup channelGroup = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);

	// channelId 字符串 -> Channel（O(1) 查找，避免 DefaultChannelGroup.find 的全量扫描）
	private final ConcurrentHashMap<String, Channel> channelStringToChannel = new ConcurrentHashMap<>();

	private final ConcurrentHashMap<String, User> userMap = new ConcurrentHashMap<>();

	// ============ WebSocket 浏览器客户端（使用 Netty WebSocket 实现，替换原来的 javax.websocket） ============
	// wsId -> Netty Channel（wsId 即为原来的 httpSessionId，由前端传入或后端生成唯一ID）
	private final ConcurrentHashMap<String, Channel> wsChannelMap = new ConcurrentHashMap<>();
	// Netty Channel -> wsId（反向映射，用于从 Channel 快速反查 wsId，避免 O(n) 遍历）
	private final ConcurrentHashMap<Channel, String> channelToWsId = new ConcurrentHashMap<>();
	// wsId -> 昵称（用户在前端自定义设置）
	private final ConcurrentHashMap<String, String> wsUserMap = new ConcurrentHashMap<>();
	// wsId -> 当前房间ID（用于离开时清理）
	private final ConcurrentHashMap<String, Integer> wsRoomMap = new ConcurrentHashMap<>();
	// wsId -> 首次登录时间戳（毫秒），用于展示在线时长
	private final ConcurrentHashMap<String, Long> wsFirstSeenMap = new ConcurrentHashMap<>();


	// ============ WebSocket 慢客户端待发缓冲（仅在连接不可写时启用） ============
	// wsId -> 待发缓冲（连接可写时直接 writeAndFlush 走快速路径，不经过队列；
	// 写缓冲超过高水位不可写时才进入该有界队列，满则丢弃最旧消息，待恢复可写后由 EventLoop 续发）
	private final ConcurrentHashMap<String, PendingSends> wsPendingSends = new ConcurrentHashMap<>();

	/**
	 * 单个 WebSocket 连接的慢客户端待发缓冲。
	 * 队列元素是已编码的 ByteBuf（已用 retainedDuplicate 增加引用计数），丢弃/清理时必须 release。
	 * draining 表示该连接的队列已有 EventLoop 任务在消费，避免重复调度。
	 */
	private static final class PendingSends {
		final ArrayDeque<ByteBuf> queue = new ArrayDeque<>();
		boolean draining;
	}

	// ============ 房间管理 ============
	private final ConcurrentHashMap<Integer, Room> roomMap = new ConcurrentHashMap<>();

	@Resource
	private RoomMapper roomMapper;

	@Resource
	private SystemLogPublisher logPublisher;

	@PostConstruct
	public void init(){
		System.out.println("正在初始化房间...");
		//加载所有房间到内存
		List<Room> roomList = roomMapper.selectAll();
		roomList.forEach(room -> roomMap.put(room.getId(), room));
		System.out.println("房间初始化完成");
	}

	/**
	 * 优雅关停：先停止接收新任务，再等待在途广播发送完成；
	 * 超时仍未结束才强制中断，避免关停时丢消息或线程泄漏。
	 */
	@PreDestroy
	public void shutdown() {
		// 1. 先停调度器：让合并窗口内已排队的任务执行完，它们会把手上的广播交给线程池
		broadcastScheduler.shutdown();
		try {
			if (!broadcastScheduler.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				broadcastScheduler.shutdownNow();
			}
		} catch (InterruptedException e) {
			broadcastScheduler.shutdownNow();
			Thread.currentThread().interrupt();
			return;
		}
		// 2. 再停线程池：不再接收新任务，等待在途推送全部发出
		broadcastExecutor.shutdown();
		try {
			if (!broadcastExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				broadcastExecutor.shutdownNow();
			}
		} catch (InterruptedException e) {
			broadcastExecutor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}

	/** 提交广播任务；返回 false 表示容器正在关停、任务已被丢弃 */
	private boolean submitBroadcast(Runnable task) {
		if (broadcastExecutor.isShutdown()) return false;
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
		if (broadcastScheduler.isShutdown()) return;
		try {
			broadcastScheduler.schedule(task, BROADCAST_MERGE_WINDOW_MS, TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException ignore) {
			// 并发关停窗口内被拒绝，直接丢弃
		}
	}

	/** 关闭所有已建立的连接（容器关停时由 NettyMain 调用） */
	public void closeAllConnections() {
		// TCP：ChannelGroup 批量关闭，会先尝试把已排队的数据写出去
		if (!channelGroup.isEmpty()) {
			channelGroup.close();
		}
		// WebSocket：逐个关闭
		for (Channel ch : wsChannelMap.values()) {
			if (ch != null && ch.isActive()) {
				ch.close();
			}
		}
	}

	public void addClient(ChannelHandlerContext ctx){
		String channelIdStr = ctx.channel().id().asLongText();
		channelGroup.add(ctx.channel());
		channelStringToChannel.put(channelIdStr, ctx.channel());
	}

	public void removeClient(ChannelHandlerContext ctx){
		String channelIdStr = ctx.channel().id().asLongText();
		// TCP 连接断开（含空闲超时、异常断网）：退出所在房间并通知房间内其他成员
		User user = userMap.get(channelIdStr);
		String userName = (user != null) ? user.getName() : null;
		boolean roomChanged = false;
		for (Room room : roomMap.values()) {
			if (room == null || !room.getUserChannelIdSet().contains(channelIdStr)) continue;
			room.removeUser(channelIdStr);
			roomChanged = true;
			if (userName != null) {
				publishRoomSystemWs(room.getId(), userName + " 离开了房间", channelIdStr);
				if (logPublisher != null) {
					logPublisher.publish("leave", userName, room.getName(),
						userName + " 离开房间 [" + room.getName() + "]");
				}
			}
		}
		if (roomChanged) {
			broadcastAllRoomUsers();
		}
		channelGroup.remove(ctx.channel());
		channelStringToChannel.remove(channelIdStr);
		// 异常断线时 userMap 可能残留，这里统一清理，避免幽灵用户
		userMap.remove(channelIdStr);
		ctx.channel().close();
	}

	public Channel getChannelByChannelId(String channelIdString){
		return channelStringToChannel.get(channelIdString);
	}
	public void addUser(User user){
		userMap.put(user.getId(), user);
	}

	public void removeUser(ChannelId id){
		userMap.remove(id.asLongText());
	}

	public User findUserByIdString(String channelIdString){
		return userMap.get(channelIdString);
	}

	public void addRoom(Room room){
		if (room == null) return;
		// 仅更新内存；房间列表广播由增删改入口显式触发，避免入房等场景重复全量广播
		roomMap.put(room.getId(), room);
	}

	public void removeRoom(Integer id) {
		Room room = roomMap.get(id);
		if (room == null) return;
		Set<String> userIds = room.getUserChannelIdSet();
		if (userIds != null) {
			// Netty TCP 客户端推送
			for (String idStr : userIds) {
				Channel ch = channelStringToChannel.get(idStr);
				if (ch != null && ch.isActive()) {
					ch.writeAndFlush("[系统]: 管理员解散了[" + room.getName() + "]\n");
				}
			}
			// Netty WebSocket 推送：异步 + 线程池（整条文本只编码一次，多成员共享）
			final String roomName = room.getName();
			submitBroadcast(() -> {
				Map<String, Object> msg = JsonUtil.newMap();
				msg.put("type", "system");
				msg.put("payload", "管理员解散了[" + roomName + "]");
				String wsText = JsonUtil.toJson(msg);
				broadcastEncodedText(userIds, wsText, null);
			});
		}
		if (userIds != null) {
			for (String idStr : userIds) {
				Integer rId = wsRoomMap.get(idStr);
				if (rId != null && rId.equals(id)) {
					wsRoomMap.remove(idStr);
				}
			}
		}
		roomMap.remove(id);
		broadcastRoomList();
		broadcastAllRoomUsers();
	}

	public Room findRoomById(Integer id){
        return roomMap.get(id);
	}

	public List<Room> getAllRoom(){
		return new ArrayList<>(roomMap.values());
	}

	/** 保证消息以单个换行结尾，兼容调用方传入的 "\n"，避免双换行 */
	private String ensureNewline(String s) {
		if (s == null) return "\n";
		return s.endsWith("\n") ? s : s + "\n";
	}

	public void publishOne(ChannelHandlerContext ctx, String s){
		ctx.channel().writeAndFlush("[服务器]对你说：" + ensureNewline(s));
	}

	public void publishOne(String targetChannelIdString, String s){
		Channel channel = channelStringToChannel.get(targetChannelIdString);
		if (channel == null || !channel.isActive()){
			return;
		}
		channel.writeAndFlush("[服务器]对你说：" + ensureNewline(s));
	}

	public void publishOne(String sourceChannelIdString, String targetChannelIdString, String s){
		Channel channel = channelStringToChannel.get(targetChannelIdString);
		if (channel == null || !channel.isActive()){
			Channel sourceChannel = getChannelByChannelId(sourceChannelIdString);
			if (sourceChannel != null){
				sourceChannel.writeAndFlush("[服务器]对你说：该用户已下线\n");
			}
			return;
		}

		String sourceUserName;
		if (sourceChannelIdString == null){
			sourceUserName = "服务器";
		}else{
			User sourceUser = findUserByIdString(sourceChannelIdString);
			if (sourceUser != null){
				sourceUserName = sourceUser.getName();
			}else{
				return;
			}
		}

        channel.writeAndFlush("[" + sourceUserName + "]对你说：" + ensureNewline(s));
    }

	public void publishAll(String s){
		channelGroup.writeAndFlush(s + "\n");
	}

	// ==================== WebSocket 客户端支持（Netty WebSocket） ====================

	/** 注册一个 WebSocket 连接（连接建立时调用） */
	public void addWsChannel(String wsId, Channel wsChannel) {
		if (wsId == null || wsChannel == null) return;
		wsChannelMap.put(wsId, wsChannel);
		channelToWsId.put(wsChannel, wsId);
		if (!wsFirstSeenMap.containsKey(wsId)) {
			wsFirstSeenMap.put(wsId, System.currentTimeMillis());
		}
	}

	/** 尝试从 Netty Channel 获取远程客户端的 IP（IPv4/IPv6） */
	public String getWsIp(Channel channel) {
		if (channel == null) return "";
		try {
			java.net.SocketAddress sa = channel.remoteAddress();
			if (sa instanceof java.net.InetSocketAddress) {
				java.net.InetAddress ia = ((java.net.InetSocketAddress) sa).getAddress();
				if (ia != null) return ia.getHostAddress();
			}
			return String.valueOf(sa);
		} catch (Exception e) {
			return "";
		}
	}

	/** 移除一个 WebSocket 连接（连接关闭时调用，自动退出所在房间、清除用户信息） */
	public void removeWsChannel(String wsId) {
		if (wsId == null) return;
		Channel oldCh = wsChannelMap.remove(wsId);
		if (oldCh != null) {
			channelToWsId.remove(oldCh);
		}
		wsFirstSeenMap.remove(wsId);
		String userName = wsUserMap.remove(wsId);
		Integer roomId = wsRoomMap.remove(wsId);
		if (roomId != null) {
			Room room = roomMap.get(roomId);
			if (room != null) {
				room.removeUser(wsId);
				if (userName != null) {
					publishRoomSystemWs(roomId, userName + " 离开了房间", wsId);
					if (logPublisher != null) {
						logPublisher.publish("leave", userName, room.getName(),
							userName + " 离开房间 [" + room.getName() + "]");
					}
					broadcastUserLeft(roomId, wsId, userName);
				}
			}
		}
		// 系统日志：登出
		if (logPublisher != null && userName != null) {
			logPublisher.publish("logout", userName, null, userName + " 登出系统");
		}
		// 清理该 Channel 的慢客户端待发缓冲（释放未发出的 ByteBuf）
		clearPendingSends(wsId);
	}

	/** 查找指定 WebSocket Channel 对应的 wsId（供 handler 内部回查，O(1) 反向映射） */
	public String getWsIdByChannel(Channel ch) {
		if (ch == null) return null;
		return channelToWsId.get(ch);
	}

	// ==================== 统一的 WebSocket 消息推送 ====================
	//
	// 发送模型：
	//   1. 广播入口把整条文本只做一次 UTF-8 编码（encodeWsText），各连接通过 retainedDuplicate
	//      共享同一块底层内存写出，避免 N 个接收者重复编码 N 次；
	//   2. 连接可写（isWritable()==true）时走快速路径直接 writeAndFlush，同一 Channel 的写
	//      由 Netty EventLoop 串行化，天然保证顺序，无需额外的应用层写线程；
	//   3. 连接不可写（写缓冲达到高水位，多为慢客户端）时，消息进入该连接的有界待发队列，
	//      满则丢弃最旧消息（丢旧保新）；待 channelWritabilityChanged 恢复可写后再续发。

	/** 把 WebSocket 文本编码为 UTF-8 ByteBuf（精确分配，一次性编码供多连接共享） */
	private static ByteBuf encodeWsText(String text) {
		ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(ByteBufUtil.utf8Bytes(text));
		ByteBufUtil.writeUtf8(buf, text);
		return buf;
	}

	/**
	 * 向单个连接发送已编码负载。
	 * payload 的所有权仍归调用方：可写时写出 retainedDuplicate()，不可写时入队 retainedDuplicate()，
	 * 方法内部不消耗 payload 本身。
	 */
	private void sendEncodedToChannel(String wsId, Channel ch, ByteBuf payload) {
		if (wsId == null || ch == null || payload == null) return;
		if (!ch.isActive()) return;
		if (ch.isWritable()) {
			// 快速路径：EventLoop 串行写，保证同一连接帧顺序；写出完成后 Netty 释放该副本
			ch.writeAndFlush(new TextWebSocketFrame(payload.retainedDuplicate()));
			return;
		}
		// 慢路径：累计待写字节超过高水位，进入每连接有界队列（丢旧保新），由 EventLoop 恢复可写后续发
		PendingSends pending = wsPendingSends.computeIfAbsent(wsId, k -> new PendingSends());
		boolean schedule = false;
		synchronized (pending) {
			// 连接可能在入队前已被清理（登出/断开），此时直接丢弃本条
			if (wsPendingSends.get(wsId) != pending) return;
			while (pending.queue.size() >= WS_QUEUE_CAPACITY) {
				ByteBuf oldest = pending.queue.pollFirst();
				if (oldest != null) oldest.release();
			}
			pending.queue.addLast(payload.retainedDuplicate());
			if (!pending.draining) {
				pending.draining = true;
				schedule = true;
			}
		}
		if (schedule) {
			schedulePendingDrain(wsId, ch, pending);
		}
	}

	/** 调度一次 EventLoop 内的队列消费任务；EventLoop 已关停时只回退标志 */
	private void schedulePendingDrain(String wsId, Channel ch, PendingSends pending) {
		try {
			ch.eventLoop().execute(() -> drainPendingSends(wsId, ch, pending));
		} catch (RejectedExecutionException e) {
			synchronized (pending) {
				pending.draining = false;
			}
		}
	}

	/** 在 Channel 的 EventLoop 线程内把待发队列中的消息依次写出，直到队列为空或再次不可写 */
	private void drainPendingSends(String wsId, Channel ch, PendingSends pending) {
		try {
			while (true) {
				ByteBuf next;
				synchronized (pending) {
					if (wsPendingSends.get(wsId) != pending || !ch.isActive()) {
						pending.draining = false;
						return;
					}
					if (!ch.isWritable() || pending.queue.isEmpty()) {
						pending.draining = false;
						return;
					}
					next = pending.queue.pollFirst();
				}
				if (next == null) continue;
				// 所有权转移给 frame，写出完成后由 Netty 释放
				ch.writeAndFlush(new TextWebSocketFrame(next));
			}
		} catch (Exception e) {
			// 兜底：任何意外都复位 draining 标志，避免队列永久卡死
			synchronized (pending) {
				pending.draining = false;
			}
		}
	}

	/** Channel 恢复可写时由 handler 回调，唤醒挂起的待发队列 */
	public void onWsChannelWritable(Channel ch) {
		if (ch == null || !ch.isActive() || !ch.isWritable()) return;
		String wsId = channelToWsId.get(ch);
		if (wsId == null) return;
		PendingSends pending = wsPendingSends.get(wsId);
		if (pending == null) return;
		synchronized (pending) {
			if (wsPendingSends.get(wsId) != pending || pending.queue.isEmpty() || pending.draining) return;
			pending.draining = true;
		}
		schedulePendingDrain(wsId, ch, pending);
	}

	/** 清理某连接的待发缓冲（断开/登出/被踢时调用），释放队列中未发出的 ByteBuf */
	private void clearPendingSends(String wsId) {
		PendingSends pending = wsPendingSends.get(wsId);
		if (pending == null) return;
		synchronized (pending) {
			wsPendingSends.remove(wsId, pending);
			ByteBuf buf;
			while ((buf = pending.queue.pollFirst()) != null) {
				buf.release();
			}
			pending.draining = false;
		}
	}

	/**
	 * 广播预编码文本给指定 wsId 集合：整条文本只编码一次，多个连接共享同一块底层内存。
	 * 不是 WebSocket 成员（TCP）或不活跃的连接自动跳过；excludeId 不为空时跳过该成员。
	 */
	private void broadcastEncodedText(Collection<String> wsIds, String text, String excludeId) {
		if (wsIds == null || wsIds.isEmpty() || text == null) return;
		ByteBuf payload = null;
		try {
			for (String idStr : wsIds) {
				if (idStr == null) continue;
				if (excludeId != null && excludeId.equals(idStr)) continue;
				Channel wsCh = wsChannelMap.get(idStr);
				if (wsCh == null || !wsCh.isActive()) continue;
				if (payload == null) payload = encodeWsText(text);
				sendEncodedToChannel(idStr, wsCh, payload);
			}
		} finally {
			if (payload != null) payload.release();
		}
	}

	/** 向所有在线 WebSocket 连接广播一条文本（整条只编码一次） */
	public void broadcastToAllWs(String text) {
		if (wsChannelMap.isEmpty() || text == null) return;
		broadcastEncodedText(wsChannelMap.keySet(), text, null);
	}

	/** 统一发送 WebSocket 消息入口（单连接发送；广播场景走 broadcastEncodedText 复用一次编码） */
	public void sendToWs(String wsId, String text) {
		if (wsId == null || text == null) return;
		Channel channel = wsChannelMap.get(wsId);
		if (channel == null || !channel.isActive()) return;
		ByteBuf payload = encodeWsText(text);
		try {
			sendEncodedToChannel(wsId, channel, payload);
		} finally {
			payload.release();
		}
	}

	/**
	 * 直接向指定 Channel 发送 JSON 文本（当调用者手头只有 Channel 时使用）。
	 * 会先通过反向映射反查 wsId（O(1)），然后走上面的统一发送逻辑，保证串行发送。
	 */
	public void sendToWs(Channel channel, String text) {
		if (channel == null || text == null) return;
		if (!channel.isActive()) return;
		// 从反向映射 O(1) 反查 wsId
		String wsId = channelToWsId.get(channel);
		if (wsId == null) {
			// 极端情况：尚未在 map 中注册，那就直接发送一次
			channel.writeAndFlush(new TextWebSocketFrame(text));
			return;
		}
		sendToWs(wsId, text);
	}

	/** WebSocket 客户端设置昵称（类似 TCP 客户端 type=1 登录） */
	public String registerWsUser(String wsId, String userName) {
		if (wsId == null || userName == null || userName.trim().isEmpty()) {
			return null;
		}
		String actualName = userName.trim();
		wsUserMap.put(wsId, actualName);
		// 系统日志广播（dashboard 会显示）
		if (logPublisher != null) {
			logPublisher.publish("login", actualName, null, actualName + " 登录系统");
		}
		return actualName;
	}

	/** 获取 WebSocket 客户端的昵称 */
	public String getWsUserName(String wsId) {
		return wsId == null ? null : wsUserMap.get(wsId);
	}

	/** WebSocket 客户端真正加入房间（会更新房间 userNum，房间内所有成员可见） */
	public Room getWsRoomById(Integer targetRoomId) {
		return roomMap.get(targetRoomId);
	}

	/**
	 * WebSocket 客户端真正加入房间（会更新房间 userNum，房间内所有成员可见）
	 */
	public void joinWsRoom(String wsId, Integer targetRoomId) {
		if (wsId == null || targetRoomId == null) return;
		if (!wsUserMap.containsKey(wsId)) return;
		Room targetRoom = roomMap.get(targetRoomId);
		if (targetRoom == null) return;

		// 如果当前已在某个房间，先离开
		Integer oldRoomId = wsRoomMap.get(wsId);
		if (oldRoomId != null && !oldRoomId.equals(targetRoomId)) {
			Room oldRoom = roomMap.get(oldRoomId);
			if (oldRoom != null) {
				oldRoom.removeUser(wsId);
				String userName = wsUserMap.get(wsId);
				if (userName != null) {
					publishRoomSystemWs(oldRoomId, userName + " 离开了房间", wsId);
					// 切房在协议层表现为「先离开旧房间再进入新房间」：同步广播 userLeft，
					// 避免其它客户端在 roomUsers 全量快照到达前把该用户同时算在旧房间里
					broadcastUserLeft(oldRoomId, wsId, userName);
				}
			}
		}

		// 加入新房间
		targetRoom.addUser(wsId);
		wsRoomMap.put(wsId, targetRoomId);
		String userName = wsUserMap.get(wsId);
		if (userName != null) {
			publishRoomSystemWs(targetRoomId, userName + " 加入了房间", wsId);
			// 系统日志：加入房间（dashboard 会显示）
			if (logPublisher != null) {
				logPublisher.publish("join", userName, targetRoom.getName(),
					userName + " 加入房间 [" + targetRoom.getName() + "]");
			}
			broadcastUserJoined(targetRoomId, wsId, userName);
		}
	}

	/** 获取指定 wsId 所在的房间 ID */
	public Integer getWsRoomId(String wsId) {
		return wsId == null ? null : wsRoomMap.get(wsId);
	}

	// ==================== 统一的房间消息推送（TCP + WebSocket） ====================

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
		Room room = roomMap.get(roomId);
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
		ByteBuf wsPayload = null;
		try {
			for (String idStr : memberIds) {
				if (StringUtils.equals(excludeId, idStr)) continue;
				Channel channel = channelStringToChannel.get(idStr);
				if (channel != null) {
					// TCP 成员
					if (channel.isActive()) {
						channel.writeAndFlush(tcpText);
					}
					continue;
				}
				// WebSocket 成员：整条消息只编码一次，多成员共享
				Channel wsChannel = wsChannelMap.get(idStr);
				if (wsChannel != null && wsChannel.isActive()) {
					if (wsPayload == null) wsPayload = encodeWsText(wsText);
					sendEncodedToChannel(idStr, wsChannel, wsPayload);
				}
			}
		} finally {
			if (wsPayload != null) wsPayload.release();
		}
	}

	/**
	 * 向房间内的 TCP 与 WebSocket 成员推送系统提示（如 xxx 加入/离开了房间）。
	 * - TCP 客户端收到: [系统]: text
	 * - WebSocket 客户端收到: {"type":"system","payload":"...","timestamp":...}
	 * excludeId 为触发提示的成员 id（wsId 或 TCP channelId），不为空时不发给该成员。
	 */
	public void publishRoomSystemWs(Integer roomId, String text, String excludeId) {
		if (roomId == null || text == null) return;
		Room room = roomMap.get(roomId);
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
	 * WebRTC 信令转发：将 forwardText 发送到房间内其他成员。
	 * 若 targetUserId 不为空，则只发送到目标用户（点对点）；否则发送到房间内除 sourceWsId 外的所有人
	 * （房间广播时整条只编码一次）。
	 */
	public void publishRoomWebRtcWs(Integer roomId, String sourceWsId, String targetUserId, String forwardText) {
		if (roomId == null || forwardText == null) return;
		Room room = roomMap.get(roomId);
		if (room == null) return;
		if (sourceWsId == null) return;

		boolean hasTarget = targetUserId != null && !targetUserId.trim().isEmpty();
		if (hasTarget) {
			// 点对点转发：仅发给目标用户
			if (!StringUtils.equals(sourceWsId, targetUserId)) {
				sendToWs(targetUserId, forwardText);
			}
			return;
		}
		// 房间内广播：除发送者外的所有 WebSocket 成员共享一次编码
		broadcastEncodedText(room.getUserChannelIdSet(), forwardText, sourceWsId);
	}

	// ==================== 房间内用户广播（roomUsers / userJoined / userLeft） ====================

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
		if (wsChannelMap.isEmpty()) return;
		broadcastEncodedText(wsChannelMap.keySet(), buildAllRoomUsersJson(), null);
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
		for (Room room : roomMap.values()) {
			if (room == null) continue;
			Map<String, Object> rj = buildRoomBaseJson(room);
			List<Map<String, Object>> userArr = new ArrayList<>();
			Set<String> ids = room.getUserChannelIdSet();
			if (ids != null) {
				for (String idStr : ids) {
					String un = wsUserMap.get(idStr);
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
	private void broadcastUserJoined(Integer roomId, String userId, String userName) {
		if (roomId == null || userId == null) return;
		Map<String, Object> msg = JsonUtil.newMap();
		msg.put("type", "userJoined");
		msg.put("roomId", roomId);
		msg.put("userId", userId);
		msg.put("userName", userName);
		broadcastEncodedText(wsChannelMap.keySet(), JsonUtil.toJson(msg), null);
	}

	/** 向所有已登录 WebSocket 客户端广播：某用户离开了某房间 */
	private void broadcastUserLeft(Integer roomId, String userId, String userName) {
		if (roomId == null || userId == null) return;
		Map<String, Object> msg = JsonUtil.newMap();
		msg.put("type", "userLeft");
		msg.put("roomId", roomId);
		msg.put("userId", userId);
		msg.put("userName", userName);
		broadcastEncodedText(wsChannelMap.keySet(), JsonUtil.toJson(msg), null);
	}

	/** 直接向指定 WebSocket 客户端发送 JSON 文本（用于登录响应、私聊等特定场景） */
	public void sendWsOne(String wsId, String text) {
		if (wsId == null || text == null) return;
		if (!wsChannelMap.containsKey(wsId)) return;
		// 通过统一入口发送，保证每个 Channel 串行发送
		sendToWs(wsId, text);
	}

	/** WebSocket 私聊：从一个 WebSocket 客户端发给另一个 WebSocket 客户端 */
	public void sendWsPrivate(String sourceWsId, String targetId, String payload) {
		if (sourceWsId == null || targetId == null) return;
		String sourceName = wsUserMap.get(sourceWsId);

		if (wsChannelMap.containsKey(targetId)) {
			Map<String, Object> json = JsonUtil.newMap();
			json.put("type", "private");
			json.put("fromUserName", sourceName == null ? "未知" : sourceName);
			json.put("fromUserId", sourceWsId);
			json.put("payload", payload);
			json.put("timestamp", System.currentTimeMillis());
			sendToWs(targetId, JsonUtil.toJson(json));
			return;
		}

		// 对方不存在，告知发送方
		sendWsOne(sourceWsId, "{\"type\":\"system\",\"payload\":\"对方已下线\"}");
	}

	/** 获取所有在线的 TCP 连接（供按 IP 踢人等管理操作使用） */
	public Collection<Channel> getAllTcpChannels() {
		return channelGroup;
	}

	/** 获取所有在线的 WebSocket Channel（供系统日志 / dashboard 推送使用） */
	public Collection<Channel> getAllWsChannels() {
		return wsChannelMap.values();
	}

	/**
	 * 获取指定房间的在线用户列表（dashboard 使用）。
	 * 返回结构：
	 *   [{ userId, userName, ip, firstSeenTs }, ...]
	 */
	public List<Map<String, Object>> getRoomOnlineUsers(Integer roomId) {
		List<Map<String, Object>> result = new ArrayList<>();
		if (roomId == null) return result;
		Room room = roomMap.get(roomId);
		if (room == null) return result;
		Set<String> ids = room.getUserChannelIdSet();
		if (ids == null) return result;
		for (String idStr : ids) {
			if (idStr == null) continue;
			Channel ch = wsChannelMap.get(idStr);
			if (ch == null || !ch.isActive()) continue;
			String un = wsUserMap.get(idStr);
			Long firstSeen = wsFirstSeenMap.get(idStr);
			Map<String, Object> u = JsonUtil.newMap();
			u.put("userId", idStr);
			u.put("userName", un == null ? "(未命名)" : un);
			u.put("ip", getWsIp(ch));
			u.put("firstSeenTs", firstSeen == null ? System.currentTimeMillis() : firstSeen);
			result.add(u);
		}
		return result;
	}

	/**
	 * 管理员强制指定 wsId 用户下线（关闭连接）。
	 * 返回：true = 成功找到并关闭，false = 找不到该用户
	 */
	public boolean kickWsUser(String wsId) {
		if (wsId == null || !wsChannelMap.containsKey(wsId)) return false;
		String userName = wsUserMap.get(wsId);
		Channel ch = wsChannelMap.get(wsId);
		try {
			if (ch != null && ch.isActive()) {
				Map<String, Object> msg = JsonUtil.newMap();
				msg.put("type", "system");
				msg.put("payload", "管理员已将你踢下线");
				msg.put("kicked", true);
				// 直接写出而不是进入慢客户端待发队列：保证通知先于关闭帧发出，不会被 close 吞掉
				ch.writeAndFlush(new TextWebSocketFrame(JsonUtil.toJson(msg)));
				ch.writeAndFlush(new CloseWebSocketFrame(4001, "kicked by admin"))
					.addListener(ChannelFutureListener.CLOSE);
			}
		} catch (Exception ignore) {}
		removeWsChannel(wsId);
		if (logPublisher != null) {
			logPublisher.publish("logout", userName,
				null, (userName == null ? "某用户" : userName) + " 被管理员强制下线");
		}
		return true;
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
		if (wsChannelMap.isEmpty()) return;
		// 整条文本只编码一次，所有连接共享；同一连接的帧顺序由 EventLoop 串行写保证
		broadcastEncodedText(wsChannelMap.keySet(), buildRoomListJson(), null);
	}

	private String buildRoomListJson() {
		Map<String, Object> root = JsonUtil.newMap();
		root.put("type", "roomList");
		List<Map<String, Object>> roomArr = new ArrayList<>();
		for (Room room : roomMap.values()) {
			if (room == null) continue;
			roomArr.add(buildRoomBaseJson(room));
		}
		root.put("rooms", roomArr);
		return JsonUtil.toJson(root);
	}

	/** 向单个 WebSocket 客户端发送一次全量房间状态（握手时使用，避免向全员广播） */
	public void sendRoomStateToOne(String wsId) {
		if (wsId == null || !wsChannelMap.containsKey(wsId)) return;
		sendWsOne(wsId, buildRoomListJson());
		sendWsOne(wsId, buildAllRoomUsersJson());
	}

	/** 向单个客户端补发一次房间-用户快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomUsersToOne(String wsId) {
		if (wsId == null || !wsChannelMap.containsKey(wsId)) return;
		sendWsOne(wsId, buildAllRoomUsersJson());
	}

	/** 向单个客户端补发一次房间列表快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomListToOne(String wsId) {
		if (wsId == null || !wsChannelMap.containsKey(wsId)) return;
		sendWsOne(wsId, buildRoomListJson());
	}
}