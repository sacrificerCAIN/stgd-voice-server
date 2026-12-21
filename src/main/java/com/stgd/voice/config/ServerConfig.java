package com.stgd.voice.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

@Component
@ConfigurationProperties(prefix = "server")
@Data
public class ServerConfig {

	private Integer port;

	/** 对外展示的主机名/IP；为空时自动获取本机 IPv4 地址 */
	private String host;

	private Integer tcpPort;

	private Integer udpPort;

	private Integer wsPort;

	/**
	 * TCP/WebSocket 连接读空闲超时时间（秒），见 application.yml。超过此时间未收到客户端数据则关闭连接。
	 * 设置为 0 或负数表示不启用。
	 */
	private Integer idleTimeoutSeconds;

	/** 获取默认路由出口 IP 时探测的目标地址（UDP connect 仅设置路由，不会真正发包） */
	private String routeProbeHost = "8.8.8.8";

	/** 获取默认路由出口 IP 时探测的目标端口 */
	private Integer routeProbePort = 53;

	/** Netty 网络层配置（线程数、写缓冲水位、HTTP 聚合上限、关停/退出等待时间等） */
	private Netty netty = new Netty();

	/** WebSocket 会话与发送配置（慢客户端待发队列容量、踢下线关闭码等） */
	private Ws ws = new Ws();

	/** 广播线程池与房间状态广播合并配置 */
	private Broadcast broadcast = new Broadcast();

	/** 解析实际生效的读空闲超时秒数：未配置或非正数返回 0（不启用） */
	public int resolveIdleTimeoutSeconds() {
		return (idleTimeoutSeconds == null || idleTimeoutSeconds <= 0) ? 0 : idleTimeoutSeconds;
	}

	@Data
	public static class Netty {
		/** Netty boss 线程数 */
		private Integer bossThreads = 1;
		/** 各协议 EventLoopGroup 的工作线程数；0 表示由 Netty 按 CPU 核数自动决定（2 * CPU） */
		private Integer workerThreads = 0;
		/** WebSocket 写缓冲低水位（字节） */
		private Integer wsWriteBufferLowWaterMark = 32 * 1024;
		/** WebSocket 写缓冲高水位（字节） */
		private Integer wsWriteBufferHighWaterMark = 64 * 1024;
		/** HTTP 聚合请求体最大长度（字节） */
		private Integer httpMaxContentLength = 65536;
		/** 服务关停时各阶段等待超时（秒） */
		private Integer shutdownTimeoutSeconds = 5;
		/** 端口绑定失败后延迟退出时间（毫秒） */
		private Integer bindFailExitDelayMs = 5000;
	}

	@Data
	public static class Ws {
		/** 每个 WebSocket 连接慢客户端待发队列容量（满后丢旧保新） */
		private Integer sendQueueCapacity = 256;
		/** 管理员踢下线时下发的 WebSocket 关闭码（前端据此识别强制下线） */
		private Integer kickCloseCode = 4001;
		/** 管理员踢下线时下发的 WebSocket 关闭原因 */
		private String kickCloseReason = "kicked by admin";
	}

	@Data
	public static class Broadcast {
		/** 广播专用线程池大小 */
		private Integer threadPoolSize = 4;
		/** 广播线程池有界队列容量 */
		private Integer queueCapacity = 10000;
		/** 房间状态广播合并窗口（毫秒） */
		private Long mergeWindowMs = 150L;
		/** 广播线程池优雅关停等待超时（秒） */
		private Integer shutdownTimeoutSeconds = 5;
	}

	/**
	 * 未显式配置 server.host 时，动态获取本机 IP：
	 * 优先取默认路由出口地址，其次取第一个可用网卡的 IPv4，最后退回 localhost。
	 * 公网/NAT 环境（如云服务器）仍建议显式配置 server.host。
	 */
	public String getHost() {
		if (host != null && !host.trim().isEmpty()) {
			return host.trim();
		}
		String ip = routeIp();
		return ip != null ? ip : "localhost";
	}

	/** 通过 UDP connect 取得默认路由出口 IP（仅设置路由，不会真正发包） */
	private String routeIp() {
		try (DatagramSocket socket = new DatagramSocket()) {
			socket.connect(InetAddress.getByName(routeProbeHost), routeProbePort);
			InetAddress local = socket.getLocalAddress();
			if (local != null && !local.isLoopbackAddress() && !local.isAnyLocalAddress()) {
				return local.getHostAddress();
			}
		} catch (Exception ignored) {
		}
		return interfaceIp();
	}

	/** 遍历可用网卡，取第一个非回环/非虚拟的 IPv4 地址 */
	private static String interfaceIp() {
		try {
			Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
			while (interfaces != null && interfaces.hasMoreElements()) {
				NetworkInterface ni = interfaces.nextElement();
				if (!ni.isUp() || ni.isLoopback() || ni.isVirtual() || ni.isPointToPoint()) {
					continue;
				}
				Enumeration<InetAddress> addresses = ni.getInetAddresses();
				while (addresses.hasMoreElements()) {
					InetAddress addr = addresses.nextElement();
					if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
						return addr.getHostAddress();
					}
				}
			}
		} catch (Exception ignored) {
		}
		try {
			return InetAddress.getLocalHost().getHostAddress();
		} catch (Exception ignored) {
			return null;
		}
	}
}