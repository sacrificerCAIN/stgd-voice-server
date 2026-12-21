package com.stgd.voice.server.initializer;

import com.stgd.voice.config.ServerConfig;
import com.stgd.voice.server.component.ConnectManager;
import com.stgd.voice.server.component.IpBlacklistManager;
import com.stgd.voice.server.handler.system.IdleEventHandler;
import com.stgd.voice.server.handler.text.TextHandler;
import com.stgd.voice.service.publish.impl.strategy.factory.MessageStrategyFactory;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.CharsetUtil;

import java.util.concurrent.TimeUnit;

/**
 * TCP 连接 pipeline 初始化器：黑名单拦截、读空闲超时、文本编解码与业务处理器装配。
 * 从 NettyMain 剥离，避免在启动类中编写协议/业务实现。
 */
public class TcpChannelInitializer extends ChannelInitializer<SocketChannel> {

	private final ServerConfig serverConfig;
	private final ConnectManager connectManager;
	private final MessageStrategyFactory messageStrategyFactory;
	private final IpBlacklistManager blacklistManager;

	public TcpChannelInitializer(ServerConfig serverConfig,
								 ConnectManager connectManager,
								 MessageStrategyFactory messageStrategyFactory,
								 IpBlacklistManager blacklistManager) {
		this.serverConfig = serverConfig;
		this.connectManager = connectManager;
		this.messageStrategyFactory = messageStrategyFactory;
		this.blacklistManager = blacklistManager;
	}

	@Override
	protected void initChannel(SocketChannel ch) {
		// === 黑名单拦截 ===
		if (blacklistManager != null && blacklistManager.rejectTcp(ch)) {
			return;
		}
		// 读空闲超时：在规定时间内没有收到客户端数据，则由 IdleStateHandler 派发 IdleStateEvent
		int idleSecs = serverConfig.resolveIdleTimeoutSeconds();
		if (idleSecs > 0) {
			ch.pipeline().addLast("idleState", new IdleStateHandler(idleSecs, 0, 0, TimeUnit.SECONDS));
			ch.pipeline().addLast("idleHandler", new IdleEventHandler("TCP"));
		}
		ch.pipeline().addLast(new StringDecoder(CharsetUtil.UTF_8));
		ch.pipeline().addLast(new StringEncoder(CharsetUtil.UTF_8));
		// TextHandler 由 new 创建（不是 Spring Bean），黑名单必须通过构造器传入，
		// 否则 TextHandler 内部的注入字段永远为 null
		ch.pipeline().addLast(new TextHandler(connectManager, messageStrategyFactory, blacklistManager));
	}
}
