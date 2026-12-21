package com.stgd.voice.server.component;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;

import java.util.ArrayDeque;

/**
 * 单个 WebSocket 连接的会话对象：
 * 通道、昵称、当前所在房间、首次连接时间戳与慢客户端待发缓冲统一挂在同一对象上，
 * 一次查找（按 wsId 或 Channel）即可拿到全部字段，避免每条消息对同一连接重复查询多个 Map。
 */
public class WsSession {

	/** 服务端在握手前生成的唯一 ID */
	final String wsId;

	/** 对应的 Netty Channel */
	final Channel channel;

	/** 首次连接时间戳（毫秒），用于展示在线时长 */
	final long firstSeenTs;

	/** 用户自定义昵称（登录后设置） */
	volatile String userName;

	/** 当前所在房间 ID（用于离开/切房时清理） */
	volatile Integer roomId;

	/**
	 * 慢客户端待发队列：仅当连接 isWritable()==false 时惰性创建。
	 * 元素是已编码的 ByteBuf（已用 retainedDuplicate 增加引用计数），丢弃/清理时必须 release。
	 * 所有访问必须在 synchronized(session) 内进行。
	 */
	ArrayDeque<ByteBuf> pendingQueue;

	/** 该连接的队列是否已有 EventLoop 任务在消费，避免重复调度；受 synchronized(session) 保护 */
	boolean draining;

	WsSession(String wsId, Channel channel, long firstSeenTs) {
		this.wsId = wsId;
		this.channel = channel;
		this.firstSeenTs = firstSeenTs;
	}
}
