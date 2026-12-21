package com.stgd.voice.server.initializer;

import com.stgd.voice.server.handler.voice.VoiceHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.DatagramChannel;

/**
 * UDP 连接 pipeline 初始化器（语音流处理）。
 * 从 NettyMain 剥离，避免在启动类中编写协议/业务实现。
 */
public class UdpChannelInitializer extends ChannelInitializer<DatagramChannel> {

	@Override
	protected void initChannel(DatagramChannel ch) {
		ch.pipeline().addLast(new VoiceHandler());
	}
}
