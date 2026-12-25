package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;
import java.util.*;

/** Call only from an authenticated, authorized administrative endpoint. */
@Service
public class GenericExpressionApprovalService {
    private final GenericExpressionDefinitionRepository repository;
    private final SemanticDefinitionRepository semantics;
    private final SchemaKnowledgeService knowledge;
    public GenericExpressionApprovalService(GenericExpressionDefinitionRepository repository,
            SemanticDefinitionRepository semantics, SchemaKnowledgeService knowledge) {
        this.repository=repository;this.semantics=semantics;this.knowledge=knowledge;
    }
    public List<GenericExpressionDefinitionRepository.Candidate> pending(String connectionId) {
        return repository.pending(connectionId,knowledge.current(connectionId).fingerprint());
    }
    public void approve(String connectionId,long id) {
        SchemaSnapshot snapshot=knowledge.current(connectionId);
        var candidate=repository.pendingById(connectionId,snapshot.fingerprint(),id)
                .orElseThrow(()->new IllegalArgumentException("Pending expression not found"));
        Set<String> terms=new HashSet<>();
        for(var d:semantics.approved(connectionId,snapshot.fingerprint())) {
            if(!"MEASURE".equalsIgnoreCase(d.kind())) continue;
            boolean physical=snapshot.tables().stream().anyMatch(t->Objects.equals(t.schema(),d.schema())
                    && Objects.equals(t.name(),d.table()) && t.columns()!=null
                    && t.columns().stream().anyMatch(c->Objects.equals(c.name(),d.column())));
            if(physical) terms.add(d.term());
        }
        candidate.expression().requireApprovedBindings(terms);
        repository.transition(connectionId,snapshot.fingerprint(),id,"APPROVED");
    }
    public void reject(String connectionId,long id) {
        repository.transition(connectionId,knowledge.current(connectionId).fingerprint(),id,"REJECTED");
    }
}
