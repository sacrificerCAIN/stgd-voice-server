package com.stgd.voice.server.component;

import com.stgd.voice.config.ServerConfig;
import lombok.SneakyThrows;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.net.BindException;

@Component
public class PortCheckListener implements ApplicationListener<ApplicationFailedEvent> {

	@Resource
	private ServerConfig serverConfig;

	@SneakyThrows
	@Override
	public void onApplicationEvent(ApplicationFailedEvent event) {
		Throwable ex = event.getException();
		while (ex != null) {
			if (ex instanceof BindException) {
				long delayMs = serverConfig.getNetty().getBindFailExitDelayMs();
				System.out.println("端口" + serverConfig.getPort()
						+ "已被占用，程序会在" + (delayMs / 1000) + "秒后关闭");
				Thread.sleep(delayMs);
				System.exit(1);
				break;
			}
			ex = ex.getCause();
		}
	}
}

