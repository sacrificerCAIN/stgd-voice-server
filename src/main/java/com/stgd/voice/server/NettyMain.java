package com.stgd.voice.server;

import com.stgd.voice.config.ServerConfig;
import com.stgd.voice.server.component.ConnectManager;
import com.stgd.voice.server.component.IpBlacklistManager;
import com.stgd.voice.server.component.SystemLogSessionRegistry;
import com.stgd.voice.server.initializer.TcpChannelInitializer;
import com.stgd.voice.server.initializer.UdpChannelInitializer;
import com.stgd.voice.server.initializer.WebSocketChannelInitializer;
import com.stgd.voice.service.publish.impl.strategy.factory.MessageStrategyFactory;
import com.stgd.voice.ws.SystemLogEndpoint;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.Future;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.net.BindException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Netty 服务器生命周期入口：只负责 EventLoopGroup/Bootstrap 创建、端口绑定、启动日志与优雅关停；
 * 各协议的 pipeline 装配与业务实现分别封装在 {@code server.initializer} 下的 ChannelInitializer 中。
 */
@Component
public class NettyMain {
	@Resource
	private ConnectManager connectManager;
	@Resource
	private IpBlacklistManager blacklistManager;
	@Resource
	private MessageStrategyFactory messageStrategyFactory;
	@Resource
	private ServerConfig serverConfig;
	@Resource
	private SystemLogEndpoint systemLogEndpoint;
	@Resource
	private SystemLogSessionRegistry systemLogSessionRegistry;

	/** 服务端 Channel（TCP/WS/UDP 监听套接字），关停时先关闭它们停止接入新连接 */
	private final List<Channel> serverChannels = new ArrayList<>();
	/** Netty 线程池，关停时逐个 shutdownGracefully 并等待终止 */
	private final List<EventLoopGroup> eventLoopGroups = new ArrayList<>();

	public void start() {
		ServerConfig.Netty nettyConfig = serverConfig.getNetty();
		EventLoopGroup bossGroup = new NioEventLoopGroup(nettyConfig.getBossThreads());
		EventLoopGroup tcpGroup = new NioEventLoopGroup(nettyConfig.getWorkerThreads());
		EventLoopGroup wsGroup = new NioEventLoopGroup(nettyConfig.getWorkerThreads());
		EventLoopGroup udpGroup = new NioEventLoopGroup(nettyConfig.getWorkerThreads());

		eventLoopGroups.add(bossGroup);
		eventLoopGroups.add(tcpGroup);
		eventLoopGroups.add(wsGroup);
		eventLoopGroups.add(udpGroup);

		// true 表示正常关停（监听 Channel 关闭或被中断），false 表示启动过程中失败
		boolean normalShutdown = false;
		try {
			// ============ TCP 服务器 ============
			ServerBootstrap tcpBootstrap = new ServerBootstrap();
			tcpBootstrap.group(bossGroup, tcpGroup)
					.channel(NioServerSocketChannel.class)
					.childHandler(new TcpChannelInitializer(serverConfig, connectManager,
							messageStrategyFactory, blacklistManager));

			ChannelFuture tcpFuture;
			try {
				tcpFuture = tcpBootstrap.bind(serverConfig.getTcpPort()).sync();
				serverChannels.add(tcpFuture.channel());
				System.out.println("TCP服务启动成功，端口：" + serverConfig.getTcpPort());
			} catch (Exception e) {
				handleBindException(e, "TCP", serverConfig.getTcpPort());
				throw e;
			}

			// ============ WebSocket 服务器 ============
			Integer wsPort = serverConfig.getWsPort();
			if (wsPort != null && wsPort > 0) {
				ServerBootstrap wsBootstrap = new ServerBootstrap();
				wsBootstrap.group(bossGroup, wsGroup)
						.channel(NioServerSocketChannel.class)
						// 写缓冲水位取自 application.yml：待写字节超过高水位时 channel.isWritable() 变为 false，
						// WsChannelManager 据此把慢客户端的后续消息转入有界待发队列（丢旧保新），防止写缓冲无限增长
						.childOption(ChannelOption.WRITE_BUFFER_WATER_MARK,
								new WriteBufferWaterMark(
										nettyConfig.getWsWriteBufferLowWaterMark(),
										nettyConfig.getWsWriteBufferHighWaterMark()))
						.childHandler(new WebSocketChannelInitializer(serverConfig, connectManager,
								blacklistManager, systemLogEndpoint, systemLogSessionRegistry));
				try {
					serverChannels.add(wsBootstrap.bind(wsPort).sync().channel());
					System.out.println("WebSocket服务启动成功，端口：" + wsPort + "（路径 /ws/chat、/ws/system-log）");
				} catch (Exception e) {
					handleBindException(e, "WebSocket", wsPort);
					throw e;
				}
			} else {
				System.out.println("未配置 server.ws-port，WebSocket 服务未启动");
			}

			// ============ UDP 服务器 ============
			Bootstrap udpBootstrap = new Bootstrap();
			udpBootstrap.group(udpGroup)
				.channel(NioDatagramChannel.class)
				.handler(new UdpChannelInitializer());

			ChannelFuture udpFuture;
			try {
				udpFuture = udpBootstrap.bind(serverConfig.getUdpPort()).sync();
				serverChannels.add(udpFuture.channel());
				System.out.println("UDP服务启动成功，端口：" + serverConfig.getUdpPort());
			} catch (Exception e) {
				handleBindException(e, "UDP", serverConfig.getUdpPort());
				throw e;
			}

			if (blacklistManager != null) blacklistManager.init();
			System.out.println("项目启动成功");
			String host = serverConfig.getHost();
			System.out.println("控制台 http://" + host + ":" + serverConfig.getPort());
			System.out.println("聊天室 http://" + host + ":" + serverConfig.getPort() + "/chat.html");

			// 等待主 TCP 服务器关闭
			tcpFuture.channel().closeFuture().sync();
			normalShutdown = true;

		} catch (InterruptedException e) {
			System.err.println("服务被中断：" + e.getMessage());
			Thread.currentThread().interrupt();
			normalShutdown = true;
		} catch (Exception e) {
			System.err.println("服务启动异常：" + e.getMessage());
			e.printStackTrace();
		} finally {
			destroy();
			if (!normalShutdown) {
				// 启动失败时不应只留 Web 端口存活（页面可用、聊天全挂），直接结束进程便于发现和重启
				System.err.println("Netty 服务未能启动，进程退出");
				System.exit(1);
			}
		}
	}

	/**
	 * 优雅关停：先停止监听，再关闭已建立连接，最后逐个关停 EventLoopGroup 并等待终止，
	 * 避免进程退出时丢弃待写数据或残留线程。可重复调用（start() 的 finally 与 Spring 容器销毁可能同时触发）。
	 */
	@PreDestroy
	public synchronized void destroy() {
		int timeoutSeconds = serverConfig.getNetty().getShutdownTimeoutSeconds();
		for (Channel serverChannel : serverChannels) {
			if (serverChannel != null && serverChannel.isOpen()) {
				serverChannel.close().awaitUninterruptibly(timeoutSeconds, TimeUnit.SECONDS);
			}
		}
		serverChannels.clear();
		if (connectManager != null) {
			connectManager.closeAllConnections();
		}
		List<Future<?>> futures = new ArrayList<>();
		for (EventLoopGroup group : eventLoopGroups) {
			futures.add(group.shutdownGracefully(0, timeoutSeconds, TimeUnit.SECONDS));
		}
		eventLoopGroups.clear();
		for (Future<?> future : futures) {
			future.awaitUninterruptibly(timeoutSeconds, TimeUnit.SECONDS);
		}
	}

	private void handleBindException(Exception e, String serviceName, Integer port) throws Exception {
		if (e.getCause() instanceof BindException) {
			long delayMs = serverConfig.getNetty().getBindFailExitDelayMs();
			System.err.println(serviceName + "端口绑定失败：" + port
					+ "，可能已被占用或没有权限，程序会在" + (delayMs / 1000) + "秒后关闭");
			Thread.sleep(delayMs);
			System.exit(1);
		}
		throw e;
	}
}
