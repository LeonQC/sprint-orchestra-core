package com.jiraagentic.app.service;

import com.jiraagentic.app.dto.CreateUserRequest;
import com.jiraagentic.app.entity.User;
import com.jiraagentic.app.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
@Slf4j
public class UserService {

    // Local demo accounts' shared password, stored only as a bcrypt hash. A public deployment sets
    // app.auth.demo-password instead, and then login never accepts this one.
    private static final String DEMO_PASSWORD = "123";

    static final int DEMO_PASSWORD_MIN_LENGTH = 12;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final String demoPassword;

    public UserService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       @Value("${app.auth.demo-password:}") String demoPassword,
                       @Value("${app.auth.demo-accounts-enabled:true}") boolean demoAccountsEnabled) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.demoPassword = demoPassword == null ? "" : demoPassword;
        // Buttons off means a public deployment. Without a demo password every account would still
        // accept "123", which is in the repo, so refuse to start instead.
        if (!demoAccountsEnabled && this.demoPassword.isBlank()) {
            throw new IllegalStateException(
                    "app.auth.demo-accounts-enabled=false needs app.auth.demo-password (APP_AUTH_DEMO_PASSWORD)");
        }
        if (!this.demoPassword.isBlank() && this.demoPassword.length() < DEMO_PASSWORD_MIN_LENGTH) {
            throw new IllegalStateException(
                    "app.auth.demo-password must be at least " + DEMO_PASSWORD_MIN_LENGTH + " characters");
        }
    }

    public List<User> findAll() {
        return userRepository.findAll();
    }

    @Cacheable(value = "users", key = "#id")
    public User findById(Long id) {
        log.info("DB lookup user id={}", id);
        return userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found: " + id));
    }

    public User findByUsername(String username) {
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("User not found: " + username));
    }

    public User create(CreateUserRequest req) {
        User user = new User();
        user.setUsername(req.getUsername());
        user.setName(req.getName());
        user.setEmail(req.getEmail());
        user.setPassword(passwordEncoder.encode(DEMO_PASSWORD));
        user.setAvatarColor(req.getAvatarColor());
        return userRepository.save(user);
    }

    public User authenticate(String username, String password) {
        // Same message for unknown user and wrong password, so login can't be used to probe usernames.
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("Invalid username or password"));
        if (user.getPassword() == null) {
            throw new RuntimeException("This account uses GitHub sign-in");
        }
        if (!passwordMatches(password, user.getPassword())) {
            throw new RuntimeException("Invalid username or password");
        }
        return user;
    }

    /**
     * Find or create a user after GitHub OAuth. Links {@code githubId} to an existing row by email when needed.
     */
    @Transactional
    @CacheEvict(value = "users", allEntries = true)
    public User upsertFromGithub(String githubId, String email, String fullName) {
        Optional<User> bySub = userRepository.findByGithubId(githubId);
        if (bySub.isPresent()) {
            User u = bySub.get();
            u.setEmail(email);
            u.setName(fullName);
            return userRepository.save(u);
        }
        Optional<User> byEmail = userRepository.findByEmail(email);
        if (byEmail.isPresent()) {
            User u = byEmail.get();
            u.setGithubId(githubId);
            u.setName(fullName);
            // Keep username/password login working for accounts that already had a password (e.g. seeded users).
            if (u.getPassword() == null && isSeedDemoEmail(u.getEmail())) {
                u.setPassword(passwordEncoder.encode(DEMO_PASSWORD));
            }
            return userRepository.save(u);
        }
        User created = new User();
        created.setUsername(generateUniqueUsernameFromEmail(email));
        created.setEmail(email);
        created.setName(fullName);
        created.setPassword(null);
        created.setGithubId(githubId);
        created.setAvatarColor("linear-gradient(135deg, #24292f, #57606a)");
        return userRepository.save(created);
    }

    /**
     * With a demo password set, every password account uses it and the stored hash is ignored, so
     * accounts that a seed script or a migration writes with "123" later still can't log in.
     */
    private boolean passwordMatches(String typed, String storedHash) {
        if (demoPassword.isBlank()) {
            return passwordEncoder.matches(typed, storedHash);
        }
        // Constant-time compare, so response time doesn't leak how many leading characters match.
        return MessageDigest.isEqual(
                demoPassword.getBytes(StandardCharsets.UTF_8),
                typed.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isSeedDemoEmail(String email) {
        return email != null
                && (email.equalsIgnoreCase("alice@example.com")
                || email.equalsIgnoreCase("john@example.com")
                || email.equalsIgnoreCase("charles@example.com"));
    }

    private String generateUniqueUsernameFromEmail(String email) {
        String local = email.split("@")[0].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
        if (local.length() > 40) {
            local = local.substring(0, 40);
        }
        if (local.isEmpty()) {
            local = "user";
        }
        String candidate = local;
        int i = 0;
        while (userRepository.existsByUsername(candidate)) {
            i++;
            String suffix = String.valueOf(i);
            candidate = local.substring(0, Math.max(1, 50 - suffix.length() - 1)) + "_" + suffix;
        }
        return candidate;
    }

    @CacheEvict(value = "users", key = "#id")
    public void delete(Long id) {
        if (!userRepository.existsById(id)) {
            throw new RuntimeException("User not found: " + id);
        }
        userRepository.deleteById(id);
    }
}
