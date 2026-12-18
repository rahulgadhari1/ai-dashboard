package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.service.SqlAgentService;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.Select;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        properties = "dashboard.adaptive.enabled=true"
)
@EnabledIfEnvironmentVariable(
        named = "DASHBOARD_RUN_LIVE_IT",
        matches = "true"
)
class AdaptiveSqlLivePipelineIT {

    @Autowired
    private SchemaKnowledgeService knowledge;

    @Autowired
    private GenericSemanticResolutionService resolver;

    @Autowired
    private StructuredAnalyticalIntentService intent;

    @Autowired
    private SemanticConceptCoverageService coverage;

    @Autowired
    private SemanticPlanPromptService prompts;

    @Autowired
    private AnalyticalSqlAstValidator ast;

    @Autowired
    private SqlValidationGateway validation;

    @Autowired
    private SqlAgentService agent;

    @Autowired
    private DatabaseConnectionRegistry registry;

    private String connection() {

        return System.getenv()
                .getOrDefault(
                        "DASHBOARD_IT_CONNECTION",
                        "default"
                );
    }

    private String question() {

        String question = System.getenv("DASHBOARD_IT_QUESTION");

        assertNotNull(
                question,
                "Set DASHBOARD_IT_QUESTION"
        );

        assertFalse(
                question.isBlank(),
                "Integration test question must not be blank"
        );

        return question;
    }

    private List<String> expectedTerms(String variable) {

        String value = System.getenv(variable);

        if (value == null || value.isBlank()) {
            return List.of();
        }

        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(term -> !term.isBlank())
                .toList();
    }

    private String normalize(String value) {

        return value == null
                ? ""
                : value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .trim();
    }

    private void verifyExpectedBindings(
            ResolvedAnalyticalRequest resolved
    ) {

        List<String> expectedMeasures =
                expectedTerms("DASHBOARD_IT_EXPECTED_MEASURES");

        List<String> expectedDimensions =
                expectedTerms("DASHBOARD_IT_EXPECTED_DIMENSIONS");

        for (String expected : expectedMeasures) {

            boolean found = resolved.measures()
                    .stream()
                    .anyMatch(binding ->
                            normalize(binding.businessTerm())
                                    .equals(normalize(expected))
                    );

            assertTrue(
                    found,
                    "Missing expected measure: " + expected
            );
        }

        for (String expected : expectedDimensions) {

            boolean found = resolved.dimensions()
                    .stream()
                    .anyMatch(binding ->
                            normalize(binding.businessTerm())
                                    .equals(normalize(expected))
                    );

            assertTrue(
                    found,
                    "Missing expected dimension: " + expected
            );
        }
    }

    @Test
    void liveSemanticToSqlToPostgresToResultRows() throws Exception {

        String id = connection();
        String question = question();

        System.out.println();
        System.out.println("==============================================");
        System.out.println(" ADAPTIVE SQL LIVE INTEGRATION TEST");
        System.out.println("==============================================");

        System.out.println("Connection ID: " + id);
        System.out.println("Question: " + question);

        /*
         * STAGE 0: SCHEMA DISCOVERY
         */

        System.out.println();
        System.out.println(
                "========== STAGE 0: SCHEMA DISCOVERY =========="
        );

        SchemaSnapshot snapshot = knowledge.current(id);

        assertNotNull(snapshot);

        assertFalse(
                snapshot.tables().isEmpty(),
                "Schema discovery returned no tables"
        );

        System.out.println(
                "Schema fingerprint: " + snapshot.fingerprint()
        );

        System.out.println(
                "Dialect: " + snapshot.dialect()
        );

        System.out.println(
                "Tables: " + snapshot.tables().size()
        );

        /*
         * STAGE 1A: BASE SEMANTIC RESOLUTION
         */

        System.out.println();
        System.out.println(
                "========== STAGE 1A: BASE SEMANTIC RESOLUTION =========="
        );

        ResolvedAnalyticalRequest base =
                resolver.resolve(id, question);

        assertNotNull(base);

        System.out.println(
                "Dimensions: " + base.dimensions()
        );

        System.out.println(
                "Measures: " + base.measures()
        );

        System.out.println(
                "Calculations: " + base.calculations()
        );

        System.out.println(
                "Unresolved: " + base.unresolvedConcepts()
        );

        System.out.println(
                "Clarification: " + base.clarificationQuestion()
        );

        assertFalse(
                base.needsClarification(),
                () -> "Semantic resolution failed: "
                        + base.clarificationQuestion()
        );

        assertEquals(
                snapshot.fingerprint(),
                base.schemaFingerprint()
        );

        verifyExpectedBindings(base);

        /*
         * STAGE 1B: STRUCTURED ANALYTICAL INTENT
         */

        System.out.println();
        System.out.println(
                "========== STAGE 1B: STRUCTURED INTENT =========="
        );

        ResolvedAnalyticalRequest resolved =
                intent.enrich(base);

        assertNotNull(resolved);

        System.out.println(
                "Dimensions: " + resolved.dimensions()
        );

        System.out.println(
                "Measures: " + resolved.measures()
        );

        System.out.println(
                "Calculations: " + resolved.calculations()
        );

        System.out.println(
                "Unresolved: " + resolved.unresolvedConcepts()
        );

        System.out.println(
                "Clarification: " + resolved.clarificationQuestion()
        );

        assertFalse(
                resolved.needsClarification(),
                () -> "Structured intent failed: "
                        + resolved.clarificationQuestion()
                        + " | "
                        + resolved.unresolvedConcepts()
        );

        assertEquals(
                snapshot.fingerprint(),
                resolved.schemaFingerprint()
        );

        verifyExpectedBindings(resolved);

        /*
         * STAGE 2: SEMANTIC COVERAGE
         */

        System.out.println();
        System.out.println(
                "========== STAGE 2: SEMANTIC COVERAGE =========="
        );

        SemanticConceptCoverageService.CoverageResult result =
                coverage.check(resolved);

        System.out.println(
                "Coverage complete: " + result.complete()
        );

        System.out.println(
                "Missing concepts: " + result.missingConcepts()
        );

        result.requireComplete();

        System.out.println(
                "Semantic coverage: PASSED"
        );

        /*
         * STAGE 2B: SQL GENERATION
         */

        System.out.println();
        System.out.println(
                "========== STAGE 2B: SQL GENERATION =========="
        );

        String semanticPrompt = prompts.build(resolved);

        assertNotNull(semanticPrompt);
        assertFalse(semanticPrompt.isBlank());

        String sql = agent.generateSql(id, question);

        assertNotNull(sql);
        assertFalse(sql.isBlank());

        System.out.println("Generated SQL:");
        System.out.println(sql);

        assertInstanceOf(
                Select.class,
                CCJSqlParserUtil.parse(sql)
        );

        /*
         * STAGE 3: SQL VALIDATION
         */

        System.out.println();
        System.out.println(
                "========== STAGE 3: SQL VALIDATION =========="
        );

        ast.validate(resolved, sql);

        validation.validate(
                id,
                snapshot,
                sql
        );

        System.out.println(
                "AST and gateway validation: PASSED"
        );

        /*
         * STAGE 4: POSTGRESQL EXPLAIN
         */

        System.out.println();
        System.out.println(
                "========== STAGE 4: POSTGRESQL EXPLAIN =========="
        );

        try (Connection connection =
                     registry.get(id).getConnection()) {

            String product =
                    connection.getMetaData()
                            .getDatabaseProductName();

            assertTrue(
                    product.toLowerCase(Locale.ROOT)
                            .contains("postgresql"),
                    "This integration test requires PostgreSQL"
            );

            try (PreparedStatement statement =
                         connection.prepareStatement("EXPLAIN " + sql)) {

                statement.setQueryTimeout(10);

                try (ResultSet rs = statement.executeQuery()) {

                    assertTrue(
                            rs.next(),
                            "PostgreSQL EXPLAIN returned no plan"
                    );

                    do {
                        System.out.println(rs.getString(1));
                    } while (rs.next());
                }
            }

            System.out.println(
                    "PostgreSQL EXPLAIN: PASSED"
            );

            /*
             * STAGE 5: RESULT VALIDATION
             */

            System.out.println();
            System.out.println(
                    "========== STAGE 5: RESULT VALIDATION =========="
            );

            connection.setReadOnly(true);

            try (PreparedStatement statement =
                         connection.prepareStatement(sql)) {

                statement.setQueryTimeout(10);
                statement.setMaxRows(20);

                try (ResultSet rs = statement.executeQuery()) {

                    int columnCount =
                            rs.getMetaData().getColumnCount();

                    assertTrue(
                            columnCount > 0,
                            "Query returned no result columns"
                    );

                    for (int i = 1; i <= columnCount; i++) {

                        String label =
                                rs.getMetaData().getColumnLabel(i);

                        assertNotNull(label);
                        assertFalse(label.isBlank());

                        System.out.println(
                                "Column " + i + ": " + label
                        );
                    }

                    int rows = 0;

                    while (rs.next()) {

                        rows++;

                        for (int i = 1; i <= columnCount; i++) {
                            rs.getObject(i);
                        }
                    }

                    System.out.println(
                            "Rows fetched: " + rows
                    );
                }
            }
        }

        System.out.println();
        System.out.println("==============================================");
        System.out.println(" ADAPTIVE SQL LIVE PIPELINE PASSED");
        System.out.println("==============================================");
    }
}