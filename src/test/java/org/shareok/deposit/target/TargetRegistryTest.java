package org.shareok.deposit.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.target.swordv2.SwordV2Target;

class TargetRegistryTest {

    @Test
    void buildsTargetsFromProfiles() {
        TargetRegistry r = new TargetRegistry("classpath:targets/*.yaml", ref -> null, List.of(), Clock.systemUTC());
        TargetId id = new TargetId("sample-target");
        assertThat(r.get(id)).isInstanceOf(SwordV2Target.class);
        TargetProfile p = r.profile(id).orElseThrow();
        assertThat(p.packaging().media()).isEqualTo(TargetProfile.Packaging.BINARY);
        assertThat(p.requestTimeout()).isEqualTo(Duration.ofSeconds(180));
        assertThat(p.defaultCollection().toString()).isEqualTo("https://repo.example.edu/swordv2/collection/1");
    }

    @Test
    void theLocalProfileLoads() {
        TargetRegistry r = new TargetRegistry("file:./config/targets/*.yaml", ref -> null, List.of(), Clock.systemUTC());
        assertThat(r.profile(new TargetId("shareok-local")).orElseThrow().onBehalfOf()).isTrue();
    }

    @Test
    void rejectsBadIds() {
        assertThatThrownBy(() -> new TargetId("Bad Id")).isInstanceOf(IllegalArgumentException.class);
    }
}
