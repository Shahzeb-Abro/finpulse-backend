package com.finpulse.controller;

import com.finpulse.config.security.UserPrincipal;
import com.finpulse.dto.request.*;
import com.finpulse.dto.response.ApiResponse;
import com.finpulse.dto.response.AuthResponse;
import com.finpulse.exception.AuthenticationException;
import com.finpulse.exception.InvalidVerificationTokenException;
import com.finpulse.service.AuthService;
import com.finpulse.service.PasswordResetService;
import com.finpulse.util.CookieUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/v1/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController {

    private final AuthService authService;
    private final PasswordResetService passwordResetService;

    @Value("${app.frontend.url}")
    private String frontendUrl;

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthResponse>> register(
            @Valid @RequestBody RegisterRequest request,
            HttpServletResponse response) {

        AuthResponse authResponse = authService.register(request, response);

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.success("Registration successful", authResponse));
    }


    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletResponse response) {

        AuthResponse authResponse = authService.login(request, response);

        return ResponseEntity.ok(ApiResponse.success("Login successful", authResponse));
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthResponse>> refreshToken(
            HttpServletRequest request,
            HttpServletResponse response) {

        String refreshToken = CookieUtil.extractCookieValue(
                request.getCookies(),
                CookieUtil.REFRESH_TOKEN_COOKIE
        );

        if (refreshToken == null) {
            throw new AuthenticationException("No refresh token found");
        }

        AuthResponse authResponse = authService.refreshToken(refreshToken, response);

        return ResponseEntity.ok(ApiResponse.success("Token refreshed", authResponse));
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @AuthenticationPrincipal UserPrincipal userPrincipal,
            HttpServletResponse response) {

        authService.logout(userPrincipal.getId(), response);

        return ResponseEntity.ok(ApiResponse.success("Logged out successfully"));
    }

    @GetMapping("/me")
    public ResponseEntity<ApiResponse<AuthResponse>> getCurrentUser(
            @AuthenticationPrincipal UserPrincipal userPrincipal) {

        AuthResponse authResponse = AuthResponse.builder()
                .id(userPrincipal.getId())
                .fullName(userPrincipal.getFullName())
                .email(userPrincipal.getEmail())
                .avatarUrl(userPrincipal.getAvatarUrl())
                .isEmailVerified(userPrincipal.getEmailVerified())
                .roles(userPrincipal.getAuthorities().stream()
                        .map(a -> a.getAuthority())
                        .collect(java.util.stream.Collectors.toSet()))
                .message("Authenticated")
                .build();

        return ResponseEntity.ok(ApiResponse.success("User retrieved", authResponse));
    }


    @PostMapping("/forgot-password")
    public ResponseEntity<ApiResponse<Void>> forgotPassword(
            @Valid @RequestBody ForgotPasswordRequest request,
            HttpServletRequest httpRequest) {

        passwordResetService.requestReset(request, httpRequest);

        return ResponseEntity.ok(ApiResponse.success(
                "If an account exists for that email, a reset link has been sent."
        ));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(
            @Valid @RequestBody ResetPasswordRequest request) {

        passwordResetService.resetPassword(request);

        return ResponseEntity.ok(ApiResponse.success(
                "Password updated successfully. Please log in with your new password."
        ));
    }


    @GetMapping("/verify-email")
    public ResponseEntity<Void> verifyEmail(
            @RequestParam String token,
            HttpServletResponse response) throws IOException {

        try {
            authService.verifyEmail(token);
            // Redirect to frontend success page
            response.sendRedirect(frontendUrl + "/login?verified=true");
        } catch (InvalidVerificationTokenException e) {
            // Redirect to frontend error page with reason
            response.sendRedirect(frontendUrl + "/login?verified=false&reason=" +
                    URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8));
        }

        return ResponseEntity.status(HttpStatus.FOUND).build();
    }

    @PostMapping("/resend-verification")
    public ResponseEntity<ApiResponse<Void>> resendVerification(
            @AuthenticationPrincipal UserPrincipal userPrincipal) {

        authService.resendVerificationEmail(userPrincipal.getId());

        return ResponseEntity.ok(ApiResponse.success(
                "Verification email sent. Please check your inbox."
        ));
    }

    @PostMapping("/change-password")
    public ResponseEntity<ApiResponse<Void>> changePassword(
            @AuthenticationPrincipal UserPrincipal userPrincipal,
            @RequestBody ChangePasswordRequestDto request
    ) {

        return authService.changePassword(userPrincipal, request);
    }
}
