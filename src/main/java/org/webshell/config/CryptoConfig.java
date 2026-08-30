package org.webshell.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.webshell.crypto.CredentialCipher;

@Configuration
public class CryptoConfig {

    @Bean
    public CredentialCipher credentialCipher(AppProperties props) {
        return new CredentialCipher(props);
    }
}
