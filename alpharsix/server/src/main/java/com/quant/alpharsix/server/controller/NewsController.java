package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.web.ApiAuthFilter;
import com.quant.alpharsix.server.service.NewsService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/news")
public class NewsController {
    private final NewsService news;

    public NewsController(NewsService news) {
        this.news = news;
    }

    @GetMapping("/items")
    public NewsService.Feed items(HttpServletRequest request, HttpServletResponse response,
                                  @RequestParam(defaultValue = "") String q,
                                  @RequestParam(defaultValue = "") String kind,
                                  @RequestParam(defaultValue = "") String sourceId,
                                  @RequestParam(defaultValue = "") String source,
                                  @RequestParam(defaultValue = "") String category,
                                  @RequestParam(defaultValue = "") String language,
                                  @RequestParam(defaultValue = "") String after,
                                  @RequestParam(defaultValue = "") String before,
                                  @RequestParam(defaultValue = "100") int limit,
                                  @RequestParam(defaultValue = "") String cursor) {
        response.setHeader("Cache-Control", "no-store");
        boolean viewer = Boolean.TRUE.equals(request.getAttribute(ApiAuthFilter.DASHBOARD_VIEWER_ATTRIBUTE));
        return news.feed(!viewer, q, kind, sourceId.isBlank() ? source : sourceId, category, language, after, before, limit, cursor);
    }

    @GetMapping("/sources")
    public Map<String, Object> sources() {
        return Map.of("sources", news.sources());
    }

    @PutMapping("/sources/{id}")
    @AuditLog(module = "NEWS", action = "saveSource")
    public NewsService.SourceView save(@PathVariable String id, @RequestBody NewsService.SourceInput input) {
        return news.save(id, input);
    }

    @DeleteMapping("/sources/{id}")
    @AuditLog(module = "NEWS", action = "removeSource")
    public Map<String, Boolean> remove(@PathVariable String id, @RequestParam long version) {
        news.remove(id, version);
        return Map.of("deleted", true);
    }

    @PostMapping("/sources/{id}/test")
    @AuditLog(module = "NEWS", action = "testSource")
    public NewsService.Outcome test(@PathVariable String id) {
        return news.run(id, true);
    }

    @PostMapping("/sources/{id}/sync")
    @AuditLog(module = "NEWS", action = "syncSource")
    public NewsService.Outcome sync(@PathVariable String id) {
        return news.run(id, false);
    }
}
