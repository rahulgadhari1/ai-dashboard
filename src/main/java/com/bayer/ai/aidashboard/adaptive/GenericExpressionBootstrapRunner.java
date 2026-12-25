package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import java.util.List;

/** Event-driven bootstrap. No startup-wide formula generation. */
@Component
@Slf4j
public class GenericExpressionBootstrapRunner {
    private final GenericExpressionBootstrapService bootstrap;
    @Value("${dashboard.semantic.expression-bootstrap.enabled:false}")
    private boolean enabled;
    public GenericExpressionBootstrapRunner(GenericExpressionBootstrapService bootstrap) { this.bootstrap=bootstrap; }
    public record MissingExpressions(String connectionId,String fingerprint,List<String> terms) {
        public MissingExpressions { terms=List.copyOf(terms); }
    }
    @EventListener
    public void onMissing(MissingExpressions event) {
        if(!enabled || event.terms().isEmpty()) return;
        var result=bootstrap.propose(event.connectionId(),event.fingerprint(),event.terms());
        if (result.inserted() == 0 && !result.rejected().isEmpty())
            log.warn("No expression candidates inserted. Verify current-fingerprint approved measures and formula support. Rejections={}",result.rejected());
        log.info("Expression bootstrap: connection={}, inserted={}, existing={}, rejected={}",
                event.connectionId(),result.inserted(),result.existing(),result.rejected().keySet());
    }
}
