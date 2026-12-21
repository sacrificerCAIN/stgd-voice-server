package com.stgd.voice.server.component;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

/**
 * WebSocket 通道管理器（传输层）：
 *   1) wsId <-> Channel 双向映射的注册与注销；
 *   2) 统一的 WS 帧编码与发送：可写连接直接写，不可写（慢客户端）进入每连接有界待发队列（丢旧保新）；
 *   3) 向指定 wsId 集合或全部连接广播文本（整条文本只编码一次，多连接共享同一块底层内存）。
 * 用户昵称、当前房间等会话状态由 WsSessionManager 维护。
 */
@Component
public class WsChannelManager {

	/**
	 * 每个 WebSocket 连接慢客户端待发队列的容量。
	 * 仅当连接写缓冲超过高水位（isWritable()==false）时消息才进入该队列；
	 * 队列满后丢弃最旧的消息，优先保证最新的房间状态/聊天消息送达。
	 */
	private static final int WS_QUEUE_CAPACITY = 256;

	// wsId -> Netty Channel（wsId 即为原来的 httpSessionId，由前端传入或后端生成唯一ID）
	private final ConcurrentHashMap<String, Channel> wsChannelMap = new ConcurrentHashMap<>();
	// Netty Channel -> wsId（反向映射，用于从 Channel 快速反查 wsId，避免 O(n) 遍历）
	private final ConcurrentHashMap<Channel, String> channelToWsId = new ConcurrentHashMap<>();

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

	// ==================== 连接注册 ====================

	/** 注册一个 WebSocket 连接（连接建立时调用） */
	public void addChannel(String wsId, Channel wsChannel) {
		if (wsId == null || wsChannel == null) return;
		wsChannelMap.put(wsId, wsChannel);
		channelToWsId.put(wsChannel, wsId);
	}

	/** 移除一个 WebSocket 连接（返回被移除的 Channel；待发缓冲由调用方在清理流程末尾释放） */
	public Channel removeChannel(String wsId) {
		if (wsId == null) return null;
		Channel oldCh = wsChannelMap.remove(wsId);
		if (oldCh != null) {
			channelToWsId.remove(oldCh);
		}
		return oldCh;
	}

	public boolean contains(String wsId) {
		return wsId != null && wsChannelMap.containsKey(wsId);
	}

	public Channel getChannel(String wsId) {
		return wsId == null ? null : wsChannelMap.get(wsId);
	}

	public boolean isEmpty() {
		return wsChannelMap.isEmpty();
	}

	/** 查找指定 WebSocket Channel 对应的 wsId（供 handler 内部回查，O(1) 反向映射） */
	public String getWsIdByChannel(Channel ch) {
		if (ch == null) return null;
		return channelToWsId.get(ch);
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

	/** 获取所有在线的 WebSocket Channel（供系统日志 / dashboard 推送使用） */
	public Collection<Channel> getAllWsChannels() {
		return wsChannelMap.values();
	}

	/** 关闭所有已建立的 WebSocket 连接（容器关停时调用） */
	public void closeAll() {
		for (Channel ch : wsChannelMap.values()) {
			if (ch != null && ch.isActive()) {
				ch.close();
			}
		}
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
	public void onChannelWritable(Channel ch) {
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
	public void clearPendingSends(String wsId) {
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
	public void broadcastEncodedText(Collection<String> wsIds, String text, String excludeId) {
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

	/** 直接向指定 WebSocket 客户端发送 JSON 文本（用于登录响应、私聊等特定场景） */
	public void sendWsOne(String wsId, String text) {
		if (wsId == null || text == null) return;
		if (!wsChannelMap.containsKey(wsId)) return;
		// 通过统一入口发送，保证每个 Channel 串行发送
		sendToWs(wsId, text);
	}
}
