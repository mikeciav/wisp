package dev.mikeciav.wisp;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.config.GuardEnv;
import dev.mikeciav.wisp.notify.NotifyActivities;
import dev.mikeciav.wisp.notify.NotifyActivitiesImpl;
import dev.mikeciav.wisp.ops.RuntimeDirectories;
import dev.mikeciav.wisp.temporal.ScheduleBootstrap;
import dev.mikeciav.wisp.temporal.TemporalWorkers;
import io.temporal.worker.WorkerFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = {"spring.config.location=optional:classpath:/application.yml",
        "spring.temporal.connection.target=local", "wisp.agent.sandbox=none", "wisp.workers.enabled=false"})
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

    @Autowired
    ApplicationContext context;

    @Test
    void contextLoadsWithoutWorkers() {
        assertThat(context.getBeansOfType(TemporalWorkers.class)).isEmpty();
        assertThat(context.getBeansOfType(ScheduleBootstrap.class)).isEmpty();
        assertThat(context.getBeansOfType(RuntimeDirectories.class)).isEmpty();
        assertThat(context.getBeansOfType(WorkerFactory.class)).isEmpty();
        assertThat(context.getBeansOfType(NotifyActivities.class).values())
                .singleElement()
                .isInstanceOf(NotifyActivitiesImpl.class);
    }
}
