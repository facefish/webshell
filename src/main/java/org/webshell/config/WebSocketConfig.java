package org.webshell.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;
import org.webshell.terminal.AuthHandshakeInterceptor;
import org.webshell.terminal.TerminalManager;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final TerminalManager terminalManager;
    private final AuthHandshakeInterceptor authInterceptor;
    private final AppProperties props;

    public WebSocketConfig(TerminalManager terminalManager, AuthHandshakeInterceptor authInterceptor,
                           AppProperties props) {
        this.terminalManager = terminalManager;
        this.authInterceptor = authInterceptor;
        this.props = props;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(terminalManager, "/ws/terminal")
                .addInterceptors(authInterceptor)
                .setAllowedOrigins(); // 同源部署：不允许跨站 WS（默认 same-origin）
    }

    /**
     * v0.5.2：容器默认 WS 消息缓冲仅 8KB，终端粘贴大段脚本会以 1009 关闭连接。
     * 上限取 webshell.terminal.ws-max-message-kb（前端同步按 4KB 分块发送，通常远低于该值）。
     * @SpringBootTest 的 MOCK 环境没有真实 WS 容器（ServletContext 缺 ServerContainer 属性），
     * 此时跳过配置而不是启动失败。
     */
    @Bean
    public ServletServerContainerFactoryBean servletServerContainerFactoryBean() {
        ServletServerContainerFactoryBean factory = new ServletServerContainerFactoryBean() {
            @Override
            public void afterPropertiesSet() {
                try {
                    super.afterPropertiesSet();
                } catch (IllegalStateException ignore) {
                    // MOCK ServletContext 无 jakarta.websocket.server.ServerContainer：跳过配置而非启动失败
                }
            }
        };
        int maxBytes = Math.max(8, props.getTerminal().getWsMaxMessageKb()) * 1024;
        factory.setMaxTextMessageBufferSize(maxBytes);
        factory.setMaxBinaryMessageBufferSize(maxBytes);
        return factory;
    }
}
