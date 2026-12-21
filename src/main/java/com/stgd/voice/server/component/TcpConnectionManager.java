package com.stgd.voice.server.component;

import com.stgd.voice.model.entity.User;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelId;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Netty TCP 客户端连接与用户会话注册表。
 * 维护 TCP Channel、channelId 与登录用户（User）的映射，并提供 TCP 文本消息发送能力。
 * 连接断开后的房间退出与广播编排由 ConnectManager 统一协调。
 */
@Component
public class TcpConnectionManager {

	private final ChannelGroup channelGroup = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);

	// channelId 字符串 -> Channel（O(1) 查找，避免 DefaultChannelGroup.find 的全量扫描）
	private final ConcurrentHashMap<String, Channel> channelStringToChannel = new ConcurrentHashMap<>();

	private final ConcurrentHashMap<String, User> userMap = new ConcurrentHashMap<>();

	public void addClient(ChannelHandlerContext ctx) {
		String channelIdStr = ctx.channel().id().asLongText();
		channelGroup.add(ctx.channel());
		channelStringToChannel.put(channelIdStr, ctx.channel());
	}

	/** 从注册表移除连接及其用户信息并关闭 Channel（房间退出/广播由调用方先行处理） */
	public void closeAndRemove(Channel channel) {
		if (channel == null) return;
		String channelIdStr = channel.id().asLongText();
		channelGroup.remove(channel);
		channelStringToChannel.remove(channelIdStr);
		// 异常断线时 userMap 可能残留，这里统一清理，避免幽灵用户
		userMap.remove(channelIdStr);
		channel.close();
	}

	public Channel getChannelByChannelId(String channelIdString) {
		return channelStringToChannel.get(channelIdString);
	}

	public void addUser(User user) {
		userMap.put(user.getId(), user);
	}

	public void removeUser(ChannelId id) {
		userMap.remove(id.asLongText());
	}

	public User findUserByIdString(String channelIdString) {
		return userMap.get(channelIdString);
	}

	/** 关闭所有已建立的 TCP 连接（容器关停时由 NettyMain 调用，会先尝试把已排队的数据写出去） */
	public void closeAll() {
		if (!channelGroup.isEmpty()) {
			channelGroup.close();
		}
	}

	/** 获取所有在线的 TCP 连接（供按 IP 踢人等管理操作使用） */
	public Collection<Channel> getAllTcpChannels() {
		return channelGroup;
	}

	/** 保证消息以单个换行结尾，兼容调用方传入的 "\n"，避免双换行 */
	private String ensureNewline(String s) {
		if (s == null) return "\n";
		return s.endsWith("\n") ? s : s + "\n";
	}

	public void publishOne(ChannelHandlerContext ctx, String s) {
		ctx.channel().writeAndFlush("[服务器]对你说：" + ensureNewline(s));
	}

	public void publishOne(String targetChannelIdString, String s) {
		Channel channel = channelStringToChannel.get(targetChannelIdString);
		if (channel == null || !channel.isActive()) {
			return;
		}
		channel.writeAndFlush("[服务器]对你说：" + ensureNewline(s));
	}

	public void publishOne(String sourceChannelIdString, String targetChannelIdString, String s) {
		Channel channel = channelStringToChannel.get(targetChannelIdString);
		if (channel == null || !channel.isActive()) {
			Channel sourceChannel = getChannelByChannelId(sourceChannelIdString);
			if (sourceChannel != null) {
				sourceChannel.writeAndFlush("[服务器]对你说：该用户已下线\n");
			}
			return;
		}

		String sourceUserName;
		if (sourceChannelIdString == null) {
			sourceUserName = "服务器";
		} else {
			User sourceUser = findUserByIdString(sourceChannelIdString);
			if (sourceUser != null) {
				sourceUserName = sourceUser.getName();
			} else {
				return;
			}
		}

		channel.writeAndFlush("[" + sourceUserName + "]对你说：" + ensureNewline(s));
	}

	public void publishAll(String s) {
		channelGroup.writeAndFlush(s + "\n");
	}
}
