package org.rx.crawler.task.common;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
public class LoginKeepAliveResult {
    private String platform;
    private String taskType;
    private String profileName;
    private String checkedUrl;
    // 本轮实际访问过的候选页面，按访问顺序；checkedUrl 是其中第一个。
    private List<String> checkedUrls = new ArrayList<>();
    private String currentUrl;
    private boolean healthy;
    private boolean loginRequired;
    private CustomCrawlStatus status;
    private String message = "";
    private LocalDateTime checkedAt = LocalDateTime.now();
    private Map<String, Object> diagnostics = new LinkedHashMap<String, Object>();
}
