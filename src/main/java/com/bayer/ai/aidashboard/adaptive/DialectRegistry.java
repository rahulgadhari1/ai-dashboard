package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
@RequiredArgsConstructor
public class DialectRegistry {
    private final List<DialectAdapter> adapters;
    public DialectAdapter require(String product) {
        return adapters.stream().filter(a -> a.supports(product)).findFirst()
            .orElseThrow(() -> new UnsupportedOperationException("No safe planning adapter for: " + product));
    }
}
