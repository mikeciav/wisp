package dev.mikeciav.wisp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "spring.temporal.connection.target=local")
class WispApplicationTest {

    @Test
    void contextLoads() {
    }
}
