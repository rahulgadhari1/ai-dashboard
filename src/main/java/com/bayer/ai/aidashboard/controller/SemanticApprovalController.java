package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.adaptive.SemanticApprovalService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/admin/semantic")
@RequiredArgsConstructor
public class SemanticApprovalController {

    private final SemanticApprovalService semanticApprovalService;

    /**
     * Retrieve pending semantic proposals.
     *
     * GET /api/admin/semantic/proposals?connectionId=default
     */
    @GetMapping("/proposals")
    public ResponseEntity<?> getProposals(
            @RequestParam(defaultValue = "default") String connectionId) {

        return ResponseEntity.ok(
                semanticApprovalService.proposals(connectionId)
        );
    }

    /**
     * Approve a semantic proposal.
     *
     * POST /api/admin/semantic/{id}/approve
     */
    @PostMapping("/{id}/approve")
    public ResponseEntity<?> approve(
            @PathVariable Long id,
            @RequestBody ApprovalRequest request) {

        semanticApprovalService.approve(
                request.connectionId(),
                id,
                request.approvedBusinessTerm(),
                request.aggregation()
        );

        return ResponseEntity.ok(
                Map.of(
                        "success", true,
                        "message", "Semantic definition approved",
                        "definitionId", id
                )
        );
    }

    /**
     * Reject a semantic proposal.
     *
     * POST /api/admin/semantic/{id}/reject
     */
    @PostMapping("/{id}/reject")
    public ResponseEntity<?> reject(
            @PathVariable Long id,
            @RequestBody RejectionRequest request) {

        semanticApprovalService.reject(
                request.connectionId(),
                id
        );

        return ResponseEntity.ok(
                Map.of(
                        "success", true,
                        "message", "Semantic definition rejected",
                        "definitionId", id
                )
        );
    }

    public record ApprovalRequest(
            String connectionId,
            String approvedBusinessTerm,
            String aggregation
    ) {
    }

    public record RejectionRequest(
            String connectionId
    ) {
    }
}