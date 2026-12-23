package org.shareok.deposit.authz;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code deposit.authorization.*}: who may deposit which publication besides its authors (plan 7.4,
 * "or they hold a configured proxy or library-staff role").
 *
 * @param staffLogins repository accounts (DSpace EPerson emails) of library staff: they may deposit
 *                    any publication, act on anyone's deposits and retry failed ones
 * @param proxies     repository account -> the VIVO person URIs it may deposit for (e.g. a
 *                    department administrator for their researchers)
 */
@ConfigurationProperties("deposit.authorization")
public record AuthorizationProperties(List<String> staffLogins, Map<String, List<String>> proxies) {

    public AuthorizationProperties {
        staffLogins = staffLogins == null ? List.of() : staffLogins.stream().filter(s -> s != null && !s.isBlank())
                .map(s -> s.strip().toLowerCase(Locale.ROOT)).toList();
        proxies = proxies == null ? Map.of() : proxies.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                e -> e.getKey().strip().toLowerCase(Locale.ROOT), e -> List.copyOf(e.getValue())));
    }

    public boolean isStaff(String login) {
        return login != null && staffLogins.contains(login.strip().toLowerCase(Locale.ROOT));
    }

    /** The VIVO people this account may deposit for; empty if it is no one's proxy. */
    public Set<String> proxiedPeople(String login) {
        return login == null ? Set.of() : Set.copyOf(proxies.getOrDefault(login.strip().toLowerCase(Locale.ROOT), List.of()));
    }
}
