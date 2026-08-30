package org.webshell;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@TestPropertySource(properties = {
        "webshell.data-dir=target/test-data",
        "spring.datasource.url=jdbc:h2:mem:testdb",
        "webshell.target-guard.allow-loopback=true",
})
class WebshellApplicationTests {

    @Test
    void contextLoads() {
    }
}
