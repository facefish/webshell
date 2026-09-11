package org.webshell.web;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.webshell.security.AppUserDetails;
import org.webshell.service.StatsService;

/** 运营概览（v0.6）：只读聚合，无写操作、不记审计 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final StatsService statsService;

    public StatsController(StatsService statsService) {
        this.statsService = statsService;
    }

    @GetMapping
    public StatsService.Overview stats(Authentication auth) {
        return statsService.overview((AppUserDetails) auth.getPrincipal());
    }
}
