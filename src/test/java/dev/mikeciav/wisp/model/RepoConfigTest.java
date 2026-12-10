package dev.mikeciav.wisp.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RepoConfigTest {

    @Test
    void setupOnly() {
        RepoConfig c = RepoConfig.parse("setup: ./gradlew build -x test");
        assertEquals("./gradlew build -x test", c.setup());
        assertFalse(c.needsMilestone3());
    }

    @Test
    void secretsNeedM3() {
        RepoConfig c = RepoConfig.parse("""
                image: eclipse-temurin:21          # milestone 3: the job container's image
                compose: docker-compose.dev.yml    # milestone 3: services the job needs (DB, etc.)
                setup: ./gradlew build -x test     # runs before the agent starts
                secrets:                           # milestone 3
                  source: railway                  # railway | nuc
                  environment: dev                 # railway only - never production
                  names: [DATABASE_URL, STRIPE_TEST_KEY]
                """);
        assertEquals("./gradlew build -x test", c.setup());
        assertTrue(c.needsMilestone3());
    }

    @Test
    void imageAloneIsIgnored() {
        assertFalse(RepoConfig.parse("image: eclipse-temurin:21").needsMilestone3());
    }

    @Test
    void emptyFileIsValid() {
        RepoConfig c = RepoConfig.parse("");
        assertNull(c.setup());
        assertFalse(c.needsMilestone3());
    }

    @Test
    void malformedThrows() {
        assertThrows(IllegalArgumentException.class, () -> RepoConfig.parse("setup: [unclosed"));
        assertThrows(IllegalArgumentException.class, () -> RepoConfig.parse("- a\n- b"));
        assertThrows(IllegalArgumentException.class, () -> RepoConfig.parse("setup: [a, b]"));
    }
}
