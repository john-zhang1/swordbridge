package org.shareok.deposit.target;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.shareok.deposit.credentials.CredentialProvider;
import org.shareok.deposit.target.dspace.DSpaceSwordV2Target;
import org.shareok.deposit.target.swordv2.SwordV2Target;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Builds one {@link DepositTarget} per profile file ({@code deposit.targets.location}, default
 * {@code file:./config/targets/*.yaml}), plus any {@link DepositTarget} beans (tests use this to
 * plug in fakes). Adding a SWORD v2 repository is a new YAML file, not code.
 */
@Component
public class TargetRegistry {

    private static final Logger log = LoggerFactory.getLogger(TargetRegistry.class);

    private final Map<TargetId, DepositTarget> targets = new TreeMap<>((a, b) -> a.value().compareTo(b.value()));
    private final Map<TargetId, TargetProfile> profiles = new TreeMap<>((a, b) -> a.value().compareTo(b.value()));

    public TargetRegistry(String location, CredentialProvider credentials, List<DepositTarget> extraTargets,
                          Clock clock) {
        this(location, credentials, extraTargets, clock, null);
    }

    /** {@code meters}: each repository call is timed by target, operation and status (null: not recorded). */
    @org.springframework.beans.factory.annotation.Autowired
    public TargetRegistry(@Value("${deposit.targets.location:file:./config/targets/*.yaml}") String location,
                          CredentialProvider credentials, List<DepositTarget> extraTargets, Clock clock,
                          org.shareok.deposit.metrics.DepositMeters meters) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        Map<TargetId, DepositTarget> supplied = new TreeMap<>((a, b) -> a.value().compareTo(b.value()));
        extraTargets.forEach(t -> supplied.put(t.id(), t));
        for (TargetProfile p : loadProfiles(location)) {
            // A DepositTarget bean with the profile's id takes its place (tests plug in fakes this way).
            DepositTarget t = supplied.remove(p.targetId());
            if (t == null) {
                t = switch (p.adapter()) {
                    case "swordv2" -> new SwordV2Target(p, credentials, http, clock);
                    case "dspace-swordv2" -> new DSpaceSwordV2Target(p, credentials, http, clock);
                    default -> throw new IllegalStateException("target " + p.id() + ": unknown adapter " + p.adapter());
                };
            }
            if (meters != null && t instanceof org.shareok.deposit.target.swordv2.SwordV2Target sword) {
                TargetId id = sword.id();
                sword.observeRequests((op, status, nanos) -> meters.targetRequest(id, op, status, nanos));
            }
            register(t, p);
        }
        supplied.values().forEach(t -> register(t, null));
        log.info("deposit targets: {}", targets.keySet());
    }

    private void register(DepositTarget t, TargetProfile p) {
        if (targets.putIfAbsent(t.id(), t) != null) {
            throw new IllegalStateException("duplicate target id " + t.id());
        }
        if (p != null) {
            profiles.put(t.id(), p);
        }
    }

    public Optional<DepositTarget> find(TargetId id) {
        return Optional.ofNullable(targets.get(id));
    }

    public DepositTarget get(TargetId id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("unknown target " + id));
    }

    public Optional<TargetProfile> profile(TargetId id) {
        return Optional.ofNullable(profiles.get(id));
    }

    public Collection<DepositTarget> all() {
        return targets.values();
    }

    /** The wizard's target ({@code deposit.wizard.target}), else the first one with a profile. */
    public TargetId wizardTarget(String configured) {
        if (configured != null && !configured.isBlank()) {
            return new TargetId(configured);
        }
        return all().stream().filter(t -> profile(t.id()).isPresent()).findFirst()
                .orElseThrow(() -> new IllegalStateException("no deposit target configured")).id();
    }

    static List<TargetProfile> loadProfiles(String location) {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory())
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        try {
            Resource[] files = new PathMatchingResourcePatternResolver().getResources(location);
            return java.util.Arrays.stream(files).map(r -> {
                try (InputStream in = r.getInputStream()) {
                    TargetProfile p = yaml.readValue(in, TargetProfile.class);
                    p.targetId(); // validates the id
                    p.defaultCollection();
                    return p;
                } catch (IOException e) {
                    throw new IllegalStateException("cannot read target profile " + r.getDescription(), e);
                }
            }).toList();
        } catch (IOException e) {
            throw new IllegalStateException("cannot list target profiles at " + location, e);
        }
    }
}
