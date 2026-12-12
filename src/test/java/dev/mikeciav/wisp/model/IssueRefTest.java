package dev.mikeciav.wisp.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IssueRefTest {

    @Test
    void workflowId() {
        assertThat(new IssueRef("o", "r", 7).workflowId()).isEqualTo("issue:o/r#7");
    }

    @Test
    void parsesOwnerRepoNumber() {
        assertThat(IssueRef.parse("o/r#7")).isEqualTo(new IssueRef("o", "r", 7));
    }

    @Test
    void rejectsMalformedInput() {
        for (String bad : new String[] {"", "o/r", "o/r#", "o/r#x", "#7", "o#7", "o/r/s#7", "o/r #7", "o/r#7 "}) {
            assertThatThrownBy(() -> IssueRef.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> IssueRef.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
