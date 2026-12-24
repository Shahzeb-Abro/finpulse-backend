package com.finpulse.service;

import com.finpulse.config.security.UserPrincipal;
import com.finpulse.dto.request.ChangePasswordRequestDto;
import com.finpulse.dto.request.LoginRequest;
import com.finpulse.dto.request.RegisterRequest;
import com.finpulse.dto.response.ApiResponse;
import com.finpulse.dto.response.AuthResponse;
import com.finpulse.entity.User;
import com.finpulse.enums.AuthProvider;
import com.finpulse.enums.EmailTemplates;
import com.finpulse.enums.Role;
import com.finpulse.exception.AuthenticationException;
import com.finpulse.exception.ResourceAlreadyExistsException;
import com.finpulse.repository.UserRepository;
import com.finpulse.util.CookieUtil;
import com.finpulse.util.EmailService;
import com.finpulse.util.JwtUtil;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtUtil jwtUtil;
    private final CookieUtil cookieUtil;
    private final EmailVerificationTokenService emailVerificationTokenService;
    private final EmailService emailService;

    @Value("${app.frontend.url}")
    private String frontendUrl;

    @Value("${app.backend.url}")
    private String applicationUrl;


    @Transactional
    public AuthResponse register(RegisterRequest request, HttpServletResponse response) {

        // Check for existing email
        if (userRepository.existsByEmail(request.getEmail())) {
            throw new ResourceAlreadyExistsException(
                    "An account with this email already exists");
        }

        // Create the user entity
        User user = User.builder()
                .fullName(request.getFullName())
                .email(request.getEmail())
                .password(passwordEncoder.encode(request.getPassword())) // BCrypt hash
                .authProvider(AuthProvider.LOCAL)
                .emailVerified(false)
                .roles(new HashSet<>(Set.of(Role.ROLE_USER)))
                .lastLoginAt(LocalDateTime.now())
                .passwordChangedAt(Instant.now())
                .build();

        user = userRepository.save(user);
        log.info("New user registered: {}", user.getEmail());

        String rawToken = emailVerificationTokenService.createTokenFor(user);
        String verifyLink = applicationUrl + "/api/v1/auth/verify-email?token=" + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);

        emailService.sendTemplatedEmail(
                user.getEmail(),
                EmailTemplates.EMAIL_VERIFICATION.name(),
                Map.of(
                        "name", user.getFullName(),
                        "verifyLink", verifyLink,
                        "expiresInHours", 24
                )
        );

        // Generate tokens and set cookies
        return authenticateAndRespond(user, response, "Registration successful");
    }

    @Transactional
    public AuthResponse login(LoginRequest request, HttpServletResponse response) {
        try {
            // This single line triggers the entire authentication chain:
            // AuthManager → DaoProvider → UserDetailsService → BCrypt compare
            Authentication authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(
                            request.getEmail(),
                            request.getPassword()
                    )
            );

            UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

            User user = userRepository.findById(userPrincipal.getId())
                    .orElseThrow(() -> new AuthenticationException("User not found"));

            // Update last login timestamp
            user.setLastLoginAt(LocalDateTime.now());
            userRepository.save(user);

            log.info("User logged in: {}", user.getEmail());

            return authenticateAndRespond(user, response, "Login successful");

        } catch (org.springframework.security.core.AuthenticationException ex) {
            // Generic message — don't reveal if email or password was wrong
            log.warn("Login failed for email: {}", request.getEmail());
            throw new AuthenticationException("Invalid email or password");
        }
    }

    @Transactional
    public AuthResponse refreshToken(String refreshToken, HttpServletResponse response) {

        // Step 1: Validate JWT structure + signature + expiry
        if (!jwtUtil.validateToken(refreshToken)) {
            throw new AuthenticationException("Invalid or expired refresh token");
        }

        // Step 2: Verify it's actually a refresh token (not an access token)
        String tokenType = jwtUtil.extractTokenType(refreshToken);
        if (!"refresh".equals(tokenType)) {
            throw new AuthenticationException("Invalid token type");
        }

        // Step 3: Extract user ID and load user
        Long userId = jwtUtil.extractUserId(refreshToken);
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AuthenticationException("User not found"));

        // Step 4: Verify token hash matches what's stored in DB
        // This catches revoked tokens (after logout or previous rotation)
        String tokenHash = hashToken(refreshToken);
        if (user.getRefreshTokenHash() == null || !user.getRefreshTokenHash().equals(tokenHash)) {
            log.warn("Refresh token hash mismatch for user: {} — possible token reuse attack", user.getEmail());
            // Clear ALL tokens — force re-login (security measure)
            userRepository.clearRefreshToken(userId);
            throw new AuthenticationException("Refresh token has been revoked");
        }

        log.info("Token refreshed for user: {}", user.getEmail());

        // Step 5: Generate new tokens (rotation)
        return authenticateAndRespond(user, response, "Token refreshed successfully");
    }

    @Transactional
    public void logout(Long userId, HttpServletResponse response) {
        userRepository.clearRefreshToken(userId);
        cookieUtil.deleteTokenCookies(response);
        log.info("User logged out: userId={}", userId);
    }


    private AuthResponse authenticateAndRespond(User user, HttpServletResponse response, String message) {

        Set<String> roles = user.getRoles().stream()
                .map(Role::name)
                .collect(Collectors.toSet());

        // Generate tokens
        String accessToken = jwtUtil.generateAccessToken(user.getEmail(), user.getId(), roles);
        String refreshToken = jwtUtil.generateRefreshToken(user.getEmail(), user.getId());

        // Store refresh token hash in DB for server-side validation
        String refreshTokenHash = hashToken(refreshToken);
        user.setRefreshTokenHash(refreshTokenHash);
        userRepository.save(user);

        // Set HttpOnly cookies
        cookieUtil.addAccessTokenCookie(response, accessToken, jwtUtil.getAccessTokenExpirationSeconds());
        cookieUtil.addRefreshTokenCookie(response, refreshToken, jwtUtil.getRefreshTokenExpirationSeconds());

        // Return user info (NOT tokens — those are in the cookies)
        return AuthResponse.builder()
                .id(user.getId())
                .fullName(user.getFullName())
                .email(user.getEmail())
                .avatarUrl(user.getAvatarUrl())
                .authProvider(user.getAuthProvider())
                .roles(roles)
                .message(message)
                .isEmailVerified(user.getEmailVerified())
                .build();
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    @Transactional
    public void verifyEmail(String token) {
        User user = emailVerificationTokenService.consumeToken(token);

        if (user.getEmailVerified() == true) {
            return;
        }

        user.setEmailVerified(true);
        userRepository.save(user);
        log.info("Email verified for user: {}", user.getEmail());
    }

    public void resendVerificationEmail(Long userId) {
        User user = userRepository.findById(userId).orElseThrow(() -> new AuthenticationException("User not found"));

        if (user.getEmailVerified() == true) {
            throw new IllegalStateException("Email is already verified");
        }

        if (user.getAuthProvider() == AuthProvider.GOOGLE) {
            throw new IllegalStateException("Cannot resend verification email for Google accounts");
        }

        String rawToken = emailVerificationTokenService.createTokenFor(user);
        String verifyLink = applicationUrl + "/api/v1/auth/verify-email?token=" + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);

        emailService.sendTemplatedEmail(
                user.getEmail(),
                EmailTemplates.EMAIL_VERIFICATION.name(),
                Map.of(
                        "name", user.getFullName(),
                        "verifyLink", verifyLink,
                        "expiresInHours", 24
                )
        );

        log.info("Verification email resent for user: {}", user.getEmail());
    }

    public ResponseEntity<ApiResponse<Void>> changePassword(UserPrincipal userPrincipal, ChangePasswordRequestDto request) {
        User user = userRepository.findById(userPrincipal.getId())
                .orElseThrow();

        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Current password is incorrect"));
        }

        if (request.getNewPassword().equals(request.getCurrentPassword())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.error("New password cannot be the same as the current password"));
        }

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        user.setPasswordChangedAt(Instant.now());
        userRepository.save(user);

        log.info("Password changed for user: {}", user.getEmail());

        emailService.sendTemplatedEmail(
                user.getEmail(),
                EmailTemplates.PASSWORD_CHANGED_NOTIFICATION.name(),
                Map.of("name", user.getFullName(), "changedAt", Instant.now())
        );

        return ResponseEntity.ok().body(ApiResponse.success("Password changed successfully"));
    }
}
