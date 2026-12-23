package org.shareok.deposit;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import org.shareok.deposit.auth.DSpaceAuthenticationProvider;
import org.shareok.deposit.auth.MetricsScrapeAuthenticationProvider;
import org.shareok.deposit.web.LoginController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.www.BasicAuthenticationEntryPoint;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/**
 * Deny by default; CSRF on for every state-changing call; strict CSP.
 *
 * <p><b>Sign-in is with a repository (DSpace) account</b> ({@link DSpaceAuthenticationProvider}):
 * people use the account they already have, the service stores no passwords, and it works against
 * DSpace 9.2 with password login (LDAP included). The wizard uses a sign-in page; the API and
 * scripts use HTTP Basic with the same accounts. A local dev user ({@code deposit.dev-user}) is
 * tried first when configured, for tests and development only. Campus SSO (for researchers without
 * a repository account) will be a further provider.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, AuthenticationManager authenticationManager) throws Exception {
        PathPatternRequestMatcher.Builder path = PathPatternRequestMatcher.withDefaults();
        BasicAuthenticationEntryPoint basic = new BasicAuthenticationEntryPoint();
        basic.setRealmName("SwordBridge");
        http.authenticationManager(authenticationManager)
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        // the monitoring system's scrape account, and nobody else
                        .requestMatchers("/actuator/prometheus").hasAuthority(MetricsScrapeAuthenticationProvider.ROLE)
                        .requestMatchers("/assets/**", "/error").permitAll()
                        .requestMatchers("/deposit/login", "/deposit/help").permitAll()
                        .requestMatchers("/", "/deposit", "/deposit/**").access(SecurityConfig::person)
                        .requestMatchers("/api/**").access(SecurityConfig::person)
                        .anyRequest().denyAll())
                .formLogin(f -> f.loginPage("/deposit/login").loginProcessingUrl("/deposit/login")
                        .usernameParameter("email").passwordParameter("password")
                        .authenticationDetailsSource(org.shareok.deposit.auth.LoginDetails::new)
                        .failureHandler(LoginController::onFailure))
                .logout(l -> l.logoutRequestMatcher(path.matcher(org.springframework.http.HttpMethod.POST, "/deposit/logout"))
                        // explicit, else HTTP Basic's default answers 204 to requests not asking for HTML
                        .logoutSuccessHandler(signedOut()))
                .httpBasic(b -> b.authenticationEntryPoint(basic))
                .exceptionHandling(e -> e
                        .defaultAuthenticationEntryPointFor(basic, path.matcher("/api/**"))
                        .defaultAuthenticationEntryPointFor(basic, path.matcher("/actuator/**"))
                        .defaultAuthenticationEntryPointFor(new LoginUrlAuthenticationEntryPoint("/deposit/login"),
                                SecurityConfig::anyOtherRequest))
                .csrf(Customizer.withDefaults())
                .headers(h -> h
                        .contentSecurityPolicy(c -> c.policyDirectives(
                                "default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'; "
                                        + "base-uri 'self'; form-action 'self'"))
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN)));
        return http.build();
    }

    private static org.springframework.security.web.authentication.logout.LogoutSuccessHandler signedOut() {
        org.springframework.security.web.authentication.logout.SimpleUrlLogoutSuccessHandler h =
                new org.springframework.security.web.authentication.logout.SimpleUrlLogoutSuccessHandler();
        h.setDefaultTargetUrl("/deposit/login?signedOut");
        return h;
    }

    /** A signed-in person: not anonymous, and not the metrics scrape account. */
    @SuppressWarnings("deprecation")
    private static org.springframework.security.authorization.AuthorizationDecision person(
            java.util.function.Supplier<org.springframework.security.core.Authentication> auth,
            org.springframework.security.web.access.intercept.RequestAuthorizationContext ctx) {
        org.springframework.security.core.Authentication a = auth.get();
        boolean ok = a != null && a.isAuthenticated()
                && !(a instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
                && a.getAuthorities().stream().noneMatch(g -> MetricsScrapeAuthenticationProvider.ROLE.equals(g.getAuthority()));
        return new org.springframework.security.authorization.AuthorizationDecision(ok);
    }

    private static boolean anyOtherRequest(HttpServletRequest request) {
        return true;
    }

    /** The dev user first (when configured), then the repository. */
    @Bean
    AuthenticationManager authenticationManager(DepositProperties props, DSpaceAuthenticationProvider dspace,
                                                MetricsScrapeAuthenticationProvider metrics) {
        List<AuthenticationProvider> providers = new ArrayList<>();
        providers.add(metrics); // only answers for its own user name
        DepositProperties.DevUser dev = props.devUser();
        if (dev != null && dev.username() != null && dev.password() != null && !dev.password().isBlank()) {
            PasswordEncoder enc = PasswordEncoderFactories.createDelegatingPasswordEncoder();
            DaoAuthenticationProvider local = new DaoAuthenticationProvider(new InMemoryUserDetailsManager(
                    User.withUsername(dev.username()).password(enc.encode(dev.password())).roles("DEPOSITOR").build()));
            local.setPasswordEncoder(enc);
            providers.add(local);
        }
        providers.add(dspace);
        return new ProviderManager(providers);
    }
}
