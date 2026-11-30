package com.jiraagentic.app.controller;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Lets the UI show and pre-check the real upload limit instead of keeping its own copy. */
@RestController
@RequestMapping("/api/attachments")
public class AttachmentLimitsController {

    @Value("${spring.servlet.multipart.max-file-size}")
    private DataSize maxFileSize;

    @GetMapping("/limits")
    @Operation(summary = "Largest attachment the server accepts, in bytes")
    public Map<String, Long> limits() {
        return Map.of("maxFileBytes", maxFileSize.toBytes());
    }
}
