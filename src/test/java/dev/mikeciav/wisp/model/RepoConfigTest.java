package dev.mikeciav.wisp.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RepoConfigTest {

    @Test
    void setupOnly() {
        RepoConfig c = RepoConfig.parse("setup: ./gradlew build -x test");
        assertThat(c.setup()).isEqualTo("./gradlew build -x test");
        assertThat(c.needsMilestone3()).isFalse();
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
        assertThat(c.setup()).isEqualTo("./gradlew build -x test");
        assertThat(c.needsMilestone3()).isTrue();
    }

    @Test
    void bareSecretsKeyNeedsM3() {
        assertThat(RepoConfig.parse("secrets:\n").needsMilestone3()).isTrue();
    }

    @Test
    void bareComposeKeyNeedsM3() {
        assertThat(RepoConfig.parse("compose:\n").needsMilestone3()).isTrue();
    }

    @Test
    void imageAloneIsIgnored() {
        assertThat(RepoConfig.parse("image: eclipse-temurin:21").needsMilestone3()).isFalse();
    }

    @Test
    void emptyFileIsValid() {
        RepoConfig c = RepoConfig.parse("");
        assertThat(c.setup()).isNull();
        assertThat(c.needsMilestone3()).isFalse();
    }

    @Test
    void malformedThrows() {
        assertThatThrownBy(() -> RepoConfig.parse("setup: [unclosed")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RepoConfig.parse("- a\n- b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RepoConfig.parse("setup: [a, b]")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void duplicateKeyThrows() {
        assertThatThrownBy(() -> RepoConfig.parse("setup: a\nsetup: b\n"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
