package com.campusfood.auth.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.auth.model.AuthModels.*;
import com.campusfood.auth.service.AuthService;
import com.campusfood.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/register")
    public ApiResponse<LoginResult> register(@Valid @RequestBody Register input) {
        return ApiResponse.success(auth.register(input));
    }

    @PostMapping("/login")
    public ApiResponse<LoginResult> login(@Valid @RequestBody Login input) {
        return ApiResponse.success(auth.login(input));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout() {
        auth.logout(RequestUser.require());
        return ApiResponse.success(null);
    }

    @GetMapping("/me")
    public ApiResponse<Profile> profile() {
        return ApiResponse.success(Profile.from(RequestUser.require()));
    }

    @PatchMapping("/me")
    public ApiResponse<Profile> update(@Valid @RequestBody ProfileInput input) {
        return ApiResponse.success(auth.updateProfile(RequestUser.require(), input));
    }

    @PostMapping("/ws-ticket")
    public ApiResponse<WsTicket> webSocketTicket() {
        return ApiResponse.success(auth.issueWsTicket(RequestUser.require()));
    }
}
