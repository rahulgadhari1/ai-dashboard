package com.bayer.ai.aidashboard.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "app.file-discovery")
public class FileDiscoveryProperties {

    private boolean enabled = true;

    private List<String> roots = new ArrayList<>();
}