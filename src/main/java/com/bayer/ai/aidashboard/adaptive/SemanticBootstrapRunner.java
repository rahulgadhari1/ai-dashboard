package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class SemanticBootstrapRunner implements ApplicationRunner {

    private final SemanticBootstrapService bootstrapService;

    @Value("${dashboard.semantic.bootstrap.enabled:false}")
    private boolean bootstrapEnabled;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String connectionId;

    @Override
    public void run(ApplicationArguments args) {

        if (!bootstrapEnabled) {
            log.info("Semantic bootstrap disabled");
            return;
        }

        log.info(
                "Starting semantic bootstrap for connection={}",
                connectionId
        );

        SemanticBootstrapService.BootstrapResult result =
                bootstrapService.bootstrap(connectionId);

        log.info(
                "Semantic bootstrap completed: connection={}, fingerprint={}, inserted={}, existing={}",
                result.connectionId(),
                result.fingerprint(),
                result.inserted(),
                result.existing()
        );
    }
}