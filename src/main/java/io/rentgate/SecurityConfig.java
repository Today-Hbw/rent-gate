package io.rentgate;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.http.HttpMethod;

@Configuration
public class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }

    @Bean UserDetailsService users(AccountService accounts) { return accounts::principal; }

    @Bean
    SecurityFilterChain security(HttpSecurity http,AccountService accounts) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/poll", "/device/pair", "/device/enroll", "/health", "/login", "/assets/**", "/error",
                                PageController.RENTAL_PAGE_PREFIX + "**", "/api/public/**").permitAll()
                        .requestMatchers("/admin/accounts/**").hasAnyRole("ADMIN","PROVIDER")
                        .anyRequest().authenticated())
                .addFilterAfter(new SessionGuard(accounts),UsernamePasswordAuthenticationFilter.class)
                .csrf(csrf -> csrf.ignoringRequestMatchers(
                        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,"/poll"),
                        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,"/device/pair"),
                        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,"/device/enroll"),
                        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,WechatPay.NOTIFY)))
                .formLogin(form -> form.loginPage("/login").defaultSuccessUrl("/", true).permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                .exceptionHandling(errors -> errors.defaultAuthenticationEntryPointFor(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), PathPatternRequestMatcher.withDefaults().matcher("/admin/**"))
                        .defaultAuthenticationEntryPointFor(new LoginUrlAuthenticationEntryPoint("/login"), AnyRequestMatcher.INSTANCE))
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                        "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; frame-ancestors 'none'; form-action 'self'")))
                .build();
    }
}
