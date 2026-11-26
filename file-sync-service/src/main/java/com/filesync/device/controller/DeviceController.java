package com.filesync.device.controller;

import com.filesync.common.response.ApiResponse;
import com.filesync.device.dto.CreateDeviceRequest;
import com.filesync.device.dto.DeviceResponse;
import com.filesync.device.entity.DeviceStatus;
import com.filesync.device.service.DeviceService;
import com.filesync.security.UserPrincipal;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/devices")
@RequiredArgsConstructor
public class DeviceController {

    private final DeviceService deviceService;

    @PostMapping
    public ResponseEntity<ApiResponse<DeviceResponse>> registerDevice(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody CreateDeviceRequest request) {
        DeviceResponse response = deviceService.registerDevice(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(response));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<DeviceResponse>>> listDevices(
            @AuthenticationPrincipal UserPrincipal principal) {
        List<DeviceResponse> devices = deviceService.listDevices(principal.getId());
        return ResponseEntity.ok(ApiResponse.success(devices));
    }
}
