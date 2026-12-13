package dev.mikeciav.wisp;

import dev.mikeciav.wisp.config.GuardEnv;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = {"spring.temporal.connection.target=local", "wisp.agent.sandbox=none"})
@Import(WispApplicationTest.EmptyGuardEnv.class)
class WispApplicationTest {

    /** Keeps the test independent of the developer's environment (e.g. an exported ANTHROPIC_API_KEY). */
    @TestConfiguration
    static class EmptyGuardEnv {
        @Bean
        GuardEnv guardEnv() {
            return new GuardEnv(Map.of());
        }
    }

    @Test
    void contextLoads() {
    }
}
