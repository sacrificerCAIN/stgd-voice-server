package com.stgd.voice.server.initializer;

import com.stgd.voice.config.ServerConfig;
import com.stgd.voice.server.component.ConnectManager;
import com.stgd.voice.server.component.IpBlacklistManager;
import com.stgd.voice.server.component.SystemLogSessionRegistry;
import com.stgd.voice.server.handler.system.IdleEventHandler;
import com.stgd.voice.server.handler.ws.ChatWsHandler;
import com.stgd.voice.server.handler.ws.ChatWsHandshaker;
import com.stgd.voice.server.handler.ws.SystemLogAuthHandler;
import com.stgd.voice.server.handler.ws.SystemLogWsHandler;
import com.stgd.voice.server.handler.ws.WebSocketPathRouter;
import com.stgd.voice.ws.SystemLogEndpoint;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;

import java.util.concurrent.TimeUnit;

/**
 * WebSocket 连接 pipeline 初始化器：黑名单拦截、读空闲超时、HTTP 编解码与握手路由装配。
 * 从 NettyMain 剥离，避免在启动类中编写协议/业务实现。
 */
public class WebSocketChannelInitializer extends ChannelInitializer<SocketChannel> {

	private final ServerConfig serverConfig;
	private final ConnectManager connectManager;
	private final IpBlacklistManager blacklistManager;
	private final SystemLogEndpoint systemLogEndpoint;
	private final SystemLogSessionRegistry systemLogSessionRegistry;

	public WebSocketChannelInitializer(ServerConfig serverConfig,
									   ConnectManager connectManager,
									   IpBlacklistManager blacklistManager,
									   SystemLogEndpoint systemLogEndpoint,
									   SystemLogSessionRegistry systemLogSessionRegistry) {
		this.serverConfig = serverConfig;
		this.connectManager = connectManager;
		this.blacklistManager = blacklistManager;
		this.systemLogEndpoint = systemLogEndpoint;
		this.systemLogSessionRegistry = systemLogSessionRegistry;
	}

	@Override
	protected void initChannel(SocketChannel ch) {
		// === 黑名单拦截：直接返回 403 Forbidden 并关闭连接
		if (blacklistManager != null && blacklistManager.rejectHttp(ch)) {
			return;
		}
		// 读空闲超时：在规定时间内没有收到客户端数据，则由 IdleStateHandler 派发 IdleStateEvent
		int idleSecs = serverConfig.resolveIdleTimeoutSeconds();
		if (idleSecs > 0) {
			ch.pipeline().addLast("idleState", new IdleStateHandler(idleSecs, 0, 0, TimeUnit.SECONDS));
			ch.pipeline().addLast("idleHandler", new IdleEventHandler("WS"));
		}
		ch.pipeline().addLast(new HttpServerCodec());
		ch.pipeline().addLast(new HttpObjectAggregator(serverConfig.getNetty().getHttpMaxContentLength()));

		// 根据第一次 HTTP 升级请求的 URI 路径，动态决定后续安装哪一套 WebSocket 子流程。
		// - /ws/chat       -> ChatWsHandshaker + WebSocketServerProtocolHandler(/ws/chat) + ChatWsHandler
		// - /ws/system-log -> SystemLogAuthHandler + WebSocketServerProtocolHandler(/ws/system-log) + SystemLogWsHandler
		final ChatWsHandler chatHandler = new ChatWsHandler(connectManager);
		if (blacklistManager != null) {
			chatHandler.setBlacklistManager(blacklistManager);
		}
		final SystemLogWsHandler logHandler = new SystemLogWsHandler(systemLogEndpoint);

		Runnable installChat = () -> {
			ch.pipeline().addLast(new ChatWsHandshaker(chatHandler));
			ch.pipeline().addLast(new WebSocketServerProtocolHandler("/ws/chat", true));
			ch.pipeline().addLast(chatHandler);
		};
		Runnable installLog = () -> {
			// 系统日志仅允许已登录用户订阅：在协议升级前校验握手 Cookie 中的 JSESSIONID
			ch.pipeline().addLast(new SystemLogAuthHandler(systemLogSessionRegistry));
			ch.pipeline().addLast(new WebSocketServerProtocolHandler("/ws/system-log", true));
			ch.pipeline().addLast(logHandler);
		};

		ch.pipeline().addLast(new WebSocketPathRouter(chatHandler, logHandler, installChat, installLog));
	}
}
