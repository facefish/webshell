package org.webshell.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.webshell.terminal.AuthHandshakeInterceptor;
import org.webshell.terminal.TerminalManager;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final TerminalManager terminalManager;
    private final AuthHandshakeInterceptor authInterceptor;

    public WebSocketConfig(TerminalManager terminalManager, AuthHandshakeInterceptor authInterceptor) {
        this.terminalManager = terminalManager;
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(terminalManager, "/ws/terminal")
                .addInterceptors(authInterceptor)
                .setAllowedOrigins(); // 同源部署：不允许跨站 WS（默认 same-origin）
    }
}
