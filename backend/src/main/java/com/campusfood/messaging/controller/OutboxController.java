package com.campusfood.messaging.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.messaging.model.OutboxStatus;
import com.campusfood.messaging.service.OutboxService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/outbox")
public class OutboxController {
    private final OutboxService outbox;

    public OutboxController(OutboxService outbox) {
        this.outbox = outbox;
    }

    @GetMapping
    public ApiResponse<List<OutboxService.EntryView>> entries(@RequestParam(required = false) OutboxStatus status,
                                                            @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.success(outbox.entries(RequestUser.admin().merchantId(), status, limit));
    }

    @PostMapping("/{id}/retry")
    public ApiResponse<Void> retry(@PathVariable UUID id) {
        outbox.retry(RequestUser.admin().merchantId(), id.toString());
        return ApiResponse.success(null);
    }
}
