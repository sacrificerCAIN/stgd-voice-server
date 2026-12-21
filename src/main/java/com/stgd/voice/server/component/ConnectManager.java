package com.stgd.voice.server.component;

import com.stgd.voice.config.ServerConfig;
import com.stgd.voice.model.entity.Room;
import com.stgd.voice.model.entity.User;
import com.stgd.voice.util.JsonUtil;
import com.stgd.voice.ws.SystemLogPublisher;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelId;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * @author Hzzz
 * 连接/用户/房间管理门面，同时支持 Netty TCP 客户端和 WebSocket 浏览器客户端。
 * 对外保持原有统一入口，内部按职责委托给各专职组件：
 *   - {@link TcpConnectionManager}：TCP 连接与用户映射、TCP 文本发送；
 *   - {@link WsChannelManager}：WebSocket 帧编码/发送与慢客户端待发队列；
 *   - {@link WsSessionManager}：WebSocket 会话注册表（每个连接一个 WsSession，统一承载通道/昵称/所在房间/首次连接时间/待发队列）；
 *   - {@link RoomManager}：房间内存注册表与启动加载；
 *   - {@link MessageBroadcaster}：广播线程池、房间消息/状态广播与快照构建。
 * 仅跨组件的业务流程（进出房间、断线清理、踢人、解散房间等）在本类中编排。
 */
@Component
public class ConnectManager {

	@Resource
	private TcpConnectionManager tcpConnectionManager;

	@Resource
	private WsChannelManager wsChannelManager;

	@Resource
	private WsSessionManager wsSessionManager;

	@Resource
	private RoomManager roomManager;

	@Resource
	private MessageBroadcaster messageBroadcaster;

	@Resource
	private SystemLogPublisher logPublisher;

	@Resource
	private ServerConfig serverConfig;

	/** 关闭所有已建立的连接（容器关停时由 NettyMain 调用） */
	public void closeAllConnections() {
		// TCP：ChannelGroup 批量关闭，会先尝试把已排队的数据写出去
		tcpConnectionManager.closeAll();
		// WebSocket：逐个关闭
		wsChannelManager.closeAll();
	}

	// ==================== TCP 连接/用户 ====================

	public void addClient(ChannelHandlerContext ctx) {
		tcpConnectionManager.addClient(ctx);
	}

	public void removeClient(ChannelHandlerContext ctx) {
		String channelIdStr = ctx.channel().id().asLongText();
		// TCP 连接断开（含空闲超时、异常断网）：退出所在房间并通知房间内其他成员
		User user = tcpConnectionManager.findUserByIdString(channelIdStr);
		String userName = (user != null) ? user.getName() : null;
		boolean roomChanged = false;
		for (Room room : roomManager.getAllRoom()) {
			if (room == null || !room.getUserChannelIdSet().contains(channelIdStr)) continue;
			room.removeUser(channelIdStr);
			roomChanged = true;
			if (userName != null) {
				messageBroadcaster.publishRoomSystemWs(room.getId(), userName + " 离开了房间", channelIdStr);
				if (logPublisher != null) {
					logPublisher.publish("leave", userName, room.getName(),
						userName + " 离开房间 [" + room.getName() + "]");
				}
			}
		}
		if (roomChanged) {
			messageBroadcaster.broadcastAllRoomUsers();
		}
		// 清理连接与用户映射并关闭 Channel，避免幽灵用户
		tcpConnectionManager.closeAndRemove(ctx.channel());
	}

	public Channel getChannelByChannelId(String channelIdString) {
		return tcpConnectionManager.getChannelByChannelId(channelIdString);
	}

	public void addUser(User user) {
		tcpConnectionManager.addUser(user);
	}

	public void removeUser(ChannelId id) {
		tcpConnectionManager.removeUser(id);
	}

	public User findUserByIdString(String channelIdString) {
		return tcpConnectionManager.findUserByIdString(channelIdString);
	}

	public void publishOne(ChannelHandlerContext ctx, String s) {
		tcpConnectionManager.publishOne(ctx, s);
	}

	public void publishOne(String targetChannelIdString, String s) {
		tcpConnectionManager.publishOne(targetChannelIdString, s);
	}

	public void publishOne(String sourceChannelIdString, String targetChannelIdString, String s) {
		tcpConnectionManager.publishOne(sourceChannelIdString, targetChannelIdString, s);
	}

	public void publishAll(String s) {
		tcpConnectionManager.publishAll(s);
	}

	/** 获取所有在线的 TCP 连接（供按 IP 踢人等管理操作使用） */
	public Collection<Channel> getAllTcpChannels() {
		return tcpConnectionManager.getAllTcpChannels();
	}

	// ==================== 房间 ====================

	public void addRoom(Room room) {
		roomManager.addRoom(room);
	}

	public void removeRoom(Integer id) {
		Room room = roomManager.findRoomById(id);
		if (room == null) return;
		Set<String> userIds = room.getUserChannelIdSet();
		if (userIds != null) {
			final String roomName = room.getName();
			// Netty TCP 推送
			for (String idStr : userIds) {
				Channel ch = tcpConnectionManager.getChannelByChannelId(idStr);
				if (ch != null && ch.isActive()) {
					ch.writeAndFlush("[系统]: 管理员解散了[" + roomName + "]\n");
				}
			}
			// Netty WebSocket 推送：异步 + 线程池（整条文本只编码一次，多成员共享）
			messageBroadcaster.publishSystemToMembersAsync(userIds, "管理员解散了[" + roomName + "]");
			// 清理成员当前房间绑定
			for (String idStr : userIds) {
				wsSessionManager.clearRoomIfMatch(idStr, id);
			}
		}
		roomManager.removeRoom(id);
		messageBroadcaster.broadcastRoomList();
		messageBroadcaster.broadcastAllRoomUsers();
	}

	public Room findRoomById(Integer id) {
		return roomManager.findRoomById(id);
	}

	public List<Room> getAllRoom() {
		return roomManager.getAllRoom();
	}

	// ==================== WebSocket 连接 ====================

	/** 注册一个 WebSocket 连接（连接建立时调用，创建统一会话并记录首次连接时间） */
	public void addWsChannel(String wsId, Channel wsChannel) {
		wsSessionManager.registerSession(wsId, wsChannel);
	}

	/** 尝试从 Netty Channel 获取远程客户端的 IP（IPv4/IPv6） */
	public String getWsIp(Channel channel) {
		return wsChannelManager.getIp(channel);
	}

	/** 移除一个 WebSocket 连接（连接关闭时调用，自动退出所在房间、清除用户信息） */
	public void removeWsChannel(String wsId) {
		if (wsId == null) return;
		WsSession session = wsSessionManager.removeSession(wsId);
		if (session == null) return;
		String userName = session.userName;
		Integer roomId = session.roomId;
		if (roomId != null) {
			Room room = roomManager.findRoomById(roomId);
			if (room != null) {
				room.removeUser(wsId);
				if (userName != null) {
					messageBroadcaster.publishRoomSystemWs(roomId, userName + " 离开了房间", wsId);
					if (logPublisher != null) {
						logPublisher.publish("leave", userName, room.getName(),
							userName + " 离开房间 [" + room.getName() + "]");
					}
					messageBroadcaster.broadcastUserLeft(roomId, wsId, userName);
				}
			}
		}
		// 系统日志：登出
		if (logPublisher != null && userName != null) {
			logPublisher.publish("logout", userName, null, userName + " 登出系统");
		}
		// 清理该会话的慢客户端待发缓冲（释放未发出的 ByteBuf）
		wsChannelManager.clearPendingSends(session);
	}

	/** 查找指定 WebSocket Channel 对应的 wsId（供 handler 内部回查，O(1) 反向映射） */
	public String getWsIdByChannel(Channel ch) {
		return wsChannelManager.getWsIdByChannel(ch);
	}

	// ==================== WebSocket 消息推送 ====================

	/** 向所有在线 WebSocket 连接广播一条文本（整条只编码一次） */
	public void broadcastToAllWs(String text) {
		wsChannelManager.broadcastToAllWs(text);
	}

	/** 统一发送 WebSocket 消息入口（单连接发送；广播场景走 broadcastEncodedText 复用一次编码） */
	public void sendToWs(String wsId, String text) {
		wsChannelManager.sendToWs(wsId, text);
	}

	/**
	 * 直接向指定 Channel 发送 JSON 文本（当调用者手头只有 Channel 时使用）。
	 * 会先通过反向映射反查 wsId（O(1)），然后走上面的统一发送逻辑，保证串行发送。
	 */
	public void sendToWs(Channel channel, String text) {
		wsChannelManager.sendToWs(channel, text);
	}

	/** Channel 恢复可写时由 handler 回调，唤醒挂起的待发队列 */
	public void onWsChannelWritable(Channel ch) {
		wsChannelManager.onChannelWritable(ch);
	}

	/** 获取所有在线的 WebSocket Channel（供系统日志 / dashboard 推送使用） */
	public Collection<Channel> getAllWsChannels() {
		return wsChannelManager.getAllWsChannels();
	}

	/** 直接向指定 WebSocket 客户端发送 JSON 文本（用于登录响应、私聊等特定场景） */
	public void sendWsOne(String wsId, String text) {
		wsChannelManager.sendWsOne(wsId, text);
	}

	/** WebSocket 私聊：从一个 WebSocket 客户端发给另一个 WebSocket 客户端 */
	public void sendWsPrivate(String sourceWsId, String targetId, String payload) {
		messageBroadcaster.sendWsPrivate(sourceWsId, targetId, payload);
	}

	// ==================== WebSocket 用户/房间会话 ====================

	/** WebSocket 客户端设置昵称（类似 TCP 客户端 type=1 登录，已在房间内时广播改名事件） */
	public String registerWsUser(String wsId, String userName) {
		String actualName = wsSessionManager.registerUserName(wsId, userName);
		if (actualName == null) return null;
		if (logPublisher != null) {
			// 系统日志广播（dashboard 会显示）
			logPublisher.publish("login", actualName, null, actualName + " 登录系统");
		}
		// 已在房间内改昵称：增量广播改名事件，避免房间用户列表继续展示旧昵称直到切房
		Integer roomId = wsSessionManager.getRoomId(wsId);
		if (roomId != null) {
			messageBroadcaster.broadcastUserRenamed(roomId, wsId, actualName);
		}
		return actualName;
	}

	/** 获取 WebSocket 客户端的昵称 */
	public String getWsUserName(String wsId) {
		return wsSessionManager.getUserName(wsId);
	}

	/** WebSocket 客户端真正加入房间（会更新房间 userNum，房间内所有成员可见） */
	public Room getWsRoomById(Integer targetRoomId) {
		return roomManager.findRoomById(targetRoomId);
	}

	/**
	 * WebSocket 客户端真正加入房间（会更新房间 userNum，房间内所有成员可见）
	 */
	public void joinWsRoom(String wsId, Integer targetRoomId) {
		if (wsId == null || targetRoomId == null) return;
		WsSession session = wsSessionManager.getSession(wsId);
		if (session == null || session.userName == null) return;
		Room targetRoom = roomManager.findRoomById(targetRoomId);
		if (targetRoom == null) return;
		String userName = session.userName;

		// 如果当前已在某个房间，先离开
		Integer oldRoomId = session.roomId;
		if (oldRoomId != null && !oldRoomId.equals(targetRoomId)) {
			Room oldRoom = roomManager.findRoomById(oldRoomId);
			if (oldRoom != null) {
				oldRoom.removeUser(wsId);
				messageBroadcaster.publishRoomSystemWs(oldRoomId, userName + " 离开了房间", wsId);
				// 切房在协议层表现为「先离开旧房间再进入新房间」：同步广播 userLeft，
				// 避免其它客户端在 roomUsers 全量快照到达前把该用户同时算在旧房间里
				messageBroadcaster.broadcastUserLeft(oldRoomId, wsId, userName);
			}
		}

		// 加入新房间
		targetRoom.addUser(wsId);
		session.roomId = targetRoomId;
		messageBroadcaster.publishRoomSystemWs(targetRoomId, userName + " 加入了房间", wsId);
		// 系统日志：加入房间（dashboard 会显示）
		if (logPublisher != null) {
			logPublisher.publish("join", userName, targetRoom.getName(),
				userName + " 加入房间 [" + targetRoom.getName() + "]");
		}
		messageBroadcaster.broadcastUserJoined(targetRoomId, wsId, userName);
	}

	/** 获取指定 wsId 所在的房间 ID */
	public Integer getWsRoomId(String wsId) {
		return wsSessionManager.getRoomId(wsId);
	}

	// ==================== 房间消息/状态推送 ====================

	/**
	 * 向房间内所有成员发送一条聊天消息（TCP 与 WebSocket 双通道）。
	 * senderWsId 为发送者的 wsId；TCP 客户端发送时传 null。
	 */
	public void publishRoomMessage(Integer roomId, String userName, String payload) {
		messageBroadcaster.publishRoomMessage(roomId, userName, payload);
	}

	public void publishRoomMessageWs(Integer roomId, String userName, String payload, String wsId) {
		messageBroadcaster.publishRoomMessageWs(roomId, userName, payload, wsId);
	}

	/**
	 * 向房间内的 TCP 与 WebSocket 成员推送系统提示（如 xxx 加入/离开了房间）。
	 * excludeId 为触发提示的成员 id（wsId 或 TCP channelId），不为空时不发给该成员。
	 */
	public void publishRoomSystemWs(Integer roomId, String text, String excludeId) {
		messageBroadcaster.publishRoomSystemWs(roomId, text, excludeId);
	}

	/**
	 * WebRTC 信令转发：将 forwardText 发送到房间内其他成员。
	 * 若 targetUserId 不为空，则只发送到目标用户（点对点）；否则发送到房间内除 sourceWsId 外的所有人。
	 */
	public void publishRoomWebRtcWs(Integer roomId, String sourceWsId, String targetUserId, String forwardText) {
		messageBroadcaster.publishRoomWebRtcWs(roomId, sourceWsId, targetUserId, forwardText);
	}

	/** 向所有已登录的 WebSocket 客户端广播全量 "房间-用户"信息 */
	public void broadcastAllRoomUsers() {
		messageBroadcaster.broadcastAllRoomUsers();
	}

	/** 向所有 WebSocket 客户端广播房间列表（房间增删改时调用） */
	public void broadcastRoomList() {
		messageBroadcaster.broadcastRoomList();
	}

	// ==================== 在线用户查询/管理 ====================

	/**
	 * 获取指定房间的在线用户列表（dashboard 使用）。
	 * 返回结构：
	 *   [{ userId, userName, ip, firstSeenTs }, ...]
	 */
	public List<Map<String, Object>> getRoomOnlineUsers(Integer roomId) {
		List<Map<String, Object>> result = new ArrayList<>();
		if (roomId == null) return result;
		Room room = roomManager.findRoomById(roomId);
		if (room == null) return result;
		Set<String> ids = room.getUserChannelIdSet();
		if (ids == null) return result;
		for (String idStr : ids) {
			if (idStr == null) continue;
			// 一次会话查找拿到通道/昵称/首次连接时间，避免多次 Map 查询
			WsSession session = wsSessionManager.getSession(idStr);
			Channel ch = session == null ? null : session.channel;
			if (ch == null || !ch.isActive()) continue;
			String un = session.userName;
			Map<String, Object> u = JsonUtil.newMap();
			u.put("userId", idStr);
			u.put("userName", un == null ? "(未命名)" : un);
			u.put("ip", wsChannelManager.getIp(ch));
			u.put("firstSeenTs", session.firstSeenTs);
			result.add(u);
		}
		return result;
	}

	/**
	 * 管理员强制指定 wsId 用户下线（关闭连接）。
	 * 返回：true = 成功找到并关闭，false = 找不到该用户
	 */
	public boolean kickWsUser(String wsId) {
		if (wsId == null) return false;
		WsSession session = wsSessionManager.getSession(wsId);
		if (session == null) return false;
		String userName = session.userName;
		Channel ch = session.channel;
		try {
			if (ch != null && ch.isActive()) {
				Map<String, Object> msg = JsonUtil.newMap();
				msg.put("type", "system");
				msg.put("payload", "管理员已将你踢下线");
				msg.put("kicked", true);
				// 直接写出而不是进入慢客户端待发队列：保证通知先于关闭帧发出，不会被 close 吞掉
				ch.writeAndFlush(new TextWebSocketFrame(JsonUtil.toJson(msg)));
				ServerConfig.Ws wsConfig = serverConfig.getWs();
				ch.writeAndFlush(new CloseWebSocketFrame(
						wsConfig.getKickCloseCode(), wsConfig.getKickCloseReason()))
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

	/** 向单个 WebSocket 客户端发送一次全量房间状态（握手时使用，避免向全员广播） */
	public void sendRoomStateToOne(String wsId) {
		messageBroadcaster.sendRoomStateToOne(wsId);
	}

	/** 向单个客户端补发一次房间-用户快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomUsersToOne(String wsId) {
		messageBroadcaster.sendRoomUsersToOne(wsId);
	}

	/** 向单个客户端补发一次房间列表快照（客户端主动查询时使用，避免请求放大为全员广播） */
	public void sendRoomListToOne(String wsId) {
		messageBroadcaster.sendRoomListToOne(wsId);
	}
}
