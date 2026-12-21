package com.stgd.voice.server.component;

import io.netty.channel.Channel;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 会话注册表：每个连接对应一个 {@link WsSession}，统一承载通道、昵称、
 * 当前所在房间、首次连接时间戳与慢客户端待发缓冲。
 * 维护 wsId 与 Channel 两个方向的索引，一次查找即可拿到全部字段；
 * 仅负责状态存取，加入/离开房间时的成员变更、通知与日志由 ConnectManager 统一协调。
 */
@Component
public class WsSessionManager {

	// wsId -> 会话（主索引）
	private final ConcurrentHashMap<String, WsSession> sessionsById = new ConcurrentHashMap<>();
	// Channel -> 会话（反向索引，O(1) 定位）
	private final ConcurrentHashMap<Channel, WsSession> sessionsByChannel = new ConcurrentHashMap<>();

	/**
	 * 注册新连接对应的会话（连接建立时调用）。
	 * 同一 wsId 重复注册时沿用原首次连接时间，并清理旧 Channel 的反向索引。
	 */
	public WsSession registerSession(String wsId, Channel channel) {
		if (wsId == null || channel == null) return null;
		WsSession old = sessionsById.get(wsId);
		long firstSeen = (old != null) ? old.firstSeenTs : System.currentTimeMillis();
		WsSession session = new WsSession(wsId, channel, firstSeen);
		sessionsById.put(wsId, session);
		if (old != null) {
			sessionsByChannel.remove(old.channel, old);
		}
		sessionsByChannel.put(channel, session);
		return session;
	}

	/** 注销会话并返回被移除的会话（调用方读取最终昵称/房间并释放待发缓冲） */
	public WsSession removeSession(String wsId) {
		if (wsId == null) return null;
		WsSession session = sessionsById.remove(wsId);
		if (session != null) {
			sessionsByChannel.remove(session.channel, session);
		}
		return session;
	}

	public WsSession getSession(String wsId) {
		return wsId == null ? null : sessionsById.get(wsId);
	}

	public WsSession getSessionByChannel(Channel channel) {
		return channel == null ? null : sessionsByChannel.get(channel);
	}

	/** 所有在线会话的弱一致视图（供广播、关停遍历使用，无需复制） */
	public Collection<WsSession> getAllSessions() {
		return sessionsById.values();
	}

	public boolean isEmpty() {
		return sessionsById.isEmpty();
	}

	/**
	 * 设置昵称（去除首尾空白）。
	 * @return 实际生效的昵称；wsId 为空、会话不存在或昵称为空时返回 null
	 */
	public String registerUserName(String wsId, String userName) {
		if (wsId == null || userName == null || userName.trim().isEmpty()) {
			return null;
		}
		WsSession session = sessionsById.get(wsId);
		if (session == null) return null;
		String actualName = userName.trim();
		session.userName = actualName;
		return actualName;
	}

	public String getUserName(String wsId) {
		WsSession session = getSession(wsId);
		return session == null ? null : session.userName;
	}

	public boolean hasUser(String wsId) {
		WsSession session = getSession(wsId);
		return session != null && session.userName != null;
	}

	public Integer getRoomId(String wsId) {
		WsSession session = getSession(wsId);
		return session == null ? null : session.roomId;
	}

	public void bindRoom(String wsId, Integer roomId) {
		if (wsId == null || roomId == null) return;
		WsSession session = sessionsById.get(wsId);
		if (session != null) {
			session.roomId = roomId;
		}
	}

	/** 仅当会话当前绑定的是指定房间时才清除，避免误清已切到其它房间的绑定 */
	public void clearRoomIfMatch(String wsId, Integer roomId) {
		if (wsId == null || roomId == null) return;
		WsSession session = sessionsById.get(wsId);
		if (session != null && roomId.equals(session.roomId)) {
			session.roomId = null;
		}
	}
}
