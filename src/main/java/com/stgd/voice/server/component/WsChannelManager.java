package com.stgd.voice.server.component;

import com.stgd.voice.config.ServerConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/**
 * WebSocket 发送管理器（传输层）：
 *   1) 统一的 WS 帧编码与发送：可写连接直接写，不可写（慢客户端）进入该会话的有界待发队列（丢旧保新）；
 *   2) 向指定 wsId 集合或全部连接广播文本（整条文本只编码一次，多连接共享同一块底层内存）；
 *   3) 连接辅助操作（IP 获取、全量 Channel 快照、关停关闭）。
 * 通道、昵称、房间与待发缓冲统一由 {@link WsSessionManager} 的 {@link WsSession} 承载，
 * 发送路径每次只查一次索引即可拿到目标连接全部字段。
 */
@Component
public class WsChannelManager {

	@Resource
	private WsSessionManager wsSessionManager;

	@Resource
	private ServerConfig serverConfig;

	/** 查找指定 WebSocket Channel 对应的 wsId（供 handler 内部回查，O(1) 反向索引） */
	public String getWsIdByChannel(Channel ch) {
		WsSession session = wsSessionManager.getSessionByChannel(ch);
		return session == null ? null : session.wsId;
	}

	/** 尝试从 Netty Channel 获取远程客户端的 IP（IPv4/IPv6） */
	public String getIp(Channel channel) {
		if (channel == null) return "";
		try {
			SocketAddress sa = channel.remoteAddress();
			if (sa instanceof InetSocketAddress) {
				InetAddress ia = ((InetSocketAddress) sa).getAddress();
				if (ia != null) return ia.getHostAddress();
			}
			return String.valueOf(sa);
		} catch (Exception e) {
			return "";
		}
	}

	/** 获取所有在线的 WebSocket Channel 快照（供按 IP 踢人等管理操作使用） */
	public Collection<Channel> getAllWsChannels() {
		Collection<WsSession> sessions = wsSessionManager.getAllSessions();
		if (sessions.isEmpty()) return Collections.emptyList();
		List<Channel> channels = new ArrayList<>(sessions.size());
		for (WsSession session : sessions) {
			if (session.channel != null) {
				channels.add(session.channel);
			}
		}
		return channels;
	}

	/** 关闭所有已建立的 WebSocket 连接（容器关停时调用） */
	public void closeAll() {
		for (WsSession session : wsSessionManager.getAllSessions()) {
			Channel ch = session.channel;
			if (ch != null && ch.isActive()) {
				ch.close();
			}
		}
	}

	/** 判断指定 wsId 的会话是否存在（供低频路径快速判空） */
	public boolean contains(String wsId) {
		return wsSessionManager.getSession(wsId) != null;
	}

	/** 当前是否没有任何 WS 会话 */
	public boolean isEmpty() {
		return wsSessionManager.isEmpty();
	}

	// ==================== 统一的 WebSocket 消息推送 ====================
	//
	// 发送模型：
	//   1. 广播入口把整条文本只做一次 UTF-8 编码（encodeWsText），各连接通过 retainedDuplicate
	//      共享同一块底层内存写出，避免 N 个接收者重复编码 N 次；
	//   2. 连接可写（isWritable()==true）时走快速路径直接 writeAndFlush，同一 Channel 的写
	//      由 Netty EventLoop 串行化，天然保证顺序，无需额外的应用层写线程；
	//   3. 连接不可写（写缓冲达到高水位，多为慢客户端）时，消息进入该会话的有界待发队列，
	//      满则丢弃最旧消息（丢旧保新）；待 channelWritabilityChanged 恢复可写后再续发。

	/** 把 WebSocket 文本编码为 UTF-8 ByteBuf（精确分配，一次性编码供多连接共享） */
	private static ByteBuf encodeWsText(String text) {
		ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(ByteBufUtil.utf8Bytes(text));
		ByteBufUtil.writeUtf8(buf, text);
		return buf;
	}

	/**
	 * 向单个会话发送已编码负载。
	 * payload 的所有权仍归调用方：可写时写出 retainedDuplicate()，不可写时入队 retainedDuplicate()，
	 * 方法内部不消耗 payload 本身。
	 */
	private void sendEncodedToSession(WsSession session, ByteBuf payload) {
		if (session == null || payload == null) return;
		Channel ch = session.channel;
		if (ch == null || !ch.isActive()) return;
		if (ch.isWritable()) {
			// 快速路径：EventLoop 串行写，保证同一连接帧顺序；写出完成后 Netty 释放该副本
			ch.writeAndFlush(new TextWebSocketFrame(payload.retainedDuplicate()));
			return;
		}
		// 慢路径：累计待写字节超过高水位，进入该会话的有界队列（丢旧保新），由 EventLoop 恢复可写后续发
		// 队列容量由 application.yml 的 server.ws.send-queue-capacity 配置
		int queueCapacity = serverConfig.getWs().getSendQueueCapacity();
		boolean schedule = false;
		synchronized (session) {
			// 会话可能在入队前已被注销（登出/断开），此时直接丢弃本条
			if (wsSessionManager.getSession(session.wsId) != session) return;
			ArrayDeque<ByteBuf> queue = session.pendingQueue;
			if (queue == null) {
				queue = new ArrayDeque<>();
				session.pendingQueue = queue;
			}
			while (queue.size() >= queueCapacity) {
				ByteBuf oldest = queue.pollFirst();
				if (oldest != null) oldest.release();
			}
			queue.addLast(payload.retainedDuplicate());
			if (!session.draining) {
				session.draining = true;
				schedule = true;
			}
		}
		if (schedule) {
			schedulePendingDrain(session);
		}
	}

	/** 调度一次 EventLoop 内的队列消费任务；EventLoop 已关停时只回退标志 */
	private void schedulePendingDrain(WsSession session) {
		try {
			session.channel.eventLoop().execute(() -> drainPendingSends(session));
		} catch (RejectedExecutionException e) {
			synchronized (session) {
				session.draining = false;
			}
		}
	}

	/** 在 Channel 的 EventLoop 线程内把待发队列中的消息依次写出，直到队列为空或再次不可写 */
	private void drainPendingSends(WsSession session) {
		try {
			Channel ch = session.channel;
			while (true) {
				ByteBuf next;
				synchronized (session) {
					ArrayDeque<ByteBuf> queue = session.pendingQueue;
					if (wsSessionManager.getSession(session.wsId) != session
							|| ch == null || !ch.isActive()
							|| !ch.isWritable()
							|| queue == null || queue.isEmpty()) {
						session.draining = false;
						return;
					}
					next = queue.pollFirst();
				}
				if (next == null) continue;
				// 所有权转移给 frame，写出完成后由 Netty 释放
				ch.writeAndFlush(new TextWebSocketFrame(next));
			}
		} catch (Exception e) {
			// 兜底：任何意外都复位 draining 标志，避免队列永久卡死
			synchronized (session) {
				session.draining = false;
			}
		}
	}

	/** Channel 恢复可写时由 handler 回调，唤醒挂起的待发队列 */
	public void onChannelWritable(Channel ch) {
		if (ch == null || !ch.isActive() || !ch.isWritable()) return;
		WsSession session = wsSessionManager.getSessionByChannel(ch);
		if (session == null) return;
		synchronized (session) {
			ArrayDeque<ByteBuf> queue = session.pendingQueue;
			if (queue == null || queue.isEmpty() || session.draining) return;
			session.draining = true;
		}
		schedulePendingDrain(session);
	}

	/** 清理某会话的待发缓冲（断开/登出/被踢时调用，需在会话注销后调用），释放未发出的 ByteBuf */
	public void clearPendingSends(WsSession session) {
		if (session == null) return;
		synchronized (session) {
			ArrayDeque<ByteBuf> queue = session.pendingQueue;
			if (queue != null) {
				ByteBuf buf;
				while ((buf = queue.pollFirst()) != null) {
					buf.release();
				}
			}
			session.draining = false;
		}
	}

	/**
	 * 广播预编码文本给指定 wsId 集合：整条文本只编码一次，多个连接共享同一块底层内存。
	 * 不是 WebSocket 成员（TCP）或不活跃的连接自动跳过；excludeId 不为空时跳过该成员。
	 */
	public void broadcastEncodedText(Collection<String> wsIds, String text, String excludeId) {
		if (wsIds == null || wsIds.isEmpty() || text == null) return;
		ByteBuf payload = null;
		try {
			for (String idStr : wsIds) {
				if (idStr == null) continue;
				if (excludeId != null && excludeId.equals(idStr)) continue;
				WsSession session = wsSessionManager.getSession(idStr);
				if (session == null || session.channel == null || !session.channel.isActive()) continue;
				if (payload == null) payload = encodeWsText(text);
				sendEncodedToSession(session, payload);
			}
		} finally {
			if (payload != null) payload.release();
		}
	}

	/** 向所有在线 WebSocket 连接广播一条文本（直接遍历会话，整条只编码一次） */
	public void broadcastToAllWs(String text) {
		if (text == null) return;
		Collection<WsSession> sessions = wsSessionManager.getAllSessions();
		if (sessions.isEmpty()) return;
		ByteBuf payload = null;
		try {
			for (WsSession session : sessions) {
				if (session == null || session.channel == null || !session.channel.isActive()) continue;
				if (payload == null) payload = encodeWsText(text);
				sendEncodedToSession(session, payload);
			}
		} finally {
			if (payload != null) payload.release();
		}
	}

	private boolean sendTextToSession(WsSession session, String text) {
		if (session == null || text == null) return false;
		Channel channel = session.channel;
		if (channel == null || !channel.isActive()) return false;
		ByteBuf payload = encodeWsText(text);
		try {
			sendEncodedToSession(session, payload);
			return true;
		} finally {
			payload.release();
		}
	}

	/** 统一发送 WebSocket 消息入口：返回是否成功定位到在线会话（广播场景走 broadcastEncodedText 复用一次编码） */
	public boolean sendToWs(String wsId, String text) {
		if (wsId == null || text == null) return false;
		return sendTextToSession(wsSessionManager.getSession(wsId), text);
	}

	/**
	 * 直接向指定 Channel 发送 JSON 文本（当调用者手头只有 Channel 时使用）。
	 * 通过反向索引一次定位会话后走统一发送逻辑，保证串行发送与背压保护。
	 */
	public boolean sendToWs(Channel channel, String text) {
		if (channel == null || text == null || !channel.isActive()) return false;
		WsSession session = wsSessionManager.getSessionByChannel(channel);
		if (session == null) {
			// 极端情况：尚未注册会话，直接发送一次
			channel.writeAndFlush(new TextWebSocketFrame(text));
			return true;
		}
		return sendTextToSession(session, text);
	}

	/** 向指定 WebSocket 客户端发送 JSON 文本（用于登录响应、私聊等特定场景）；返回是否成功定位到在线会话 */
	public boolean sendWsOne(String wsId, String text) {
		if (wsId == null || text == null) return false;
		return sendTextToSession(wsSessionManager.getSession(wsId), text);
	}
}
