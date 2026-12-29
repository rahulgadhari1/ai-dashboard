# AI Analytics Dashboard — Backend (`ai-dashboard`)

Spring Boot 3.3 + Spring AI backend for schema-agnostic natural-language analytics, governed SQL generation, SSE agent streaming, multi-turn drill-downs, and semantic approval workflows.

## Architecture Overview

The backend is organized around a deterministic, schema-grounded SQL pipeline (`com.bayer.ai.aidashboard`):

* **Controllers & Streaming (`controller/`, `agent/StreamingAgentController.java`)**
  * Exposes `/api/analyze`, `/api/agent/stream` (SSE step/session/complete events), and `/api/admin/semantic/**` endpoints.
* **Adaptive SQL & Semantic Layer (`adaptive/`)**
  * Discovers JDBC schema metadata and computes schema fingerprints (`JdbcSchemaDiscoveryService`, `SchemaKnowledgeService`, `SchemaGraphService`).
  * Resolves semantic bindings, expressions, and temporal contracts (`GenericSemanticResolutionService`, `GenericExpressionResolutionService`, `AnalyticalExpressionSqlCompiler`, `TemporalContractAdapter`).
  * Builds deterministic multi-fact CTE skeletons (`MultiFactCteSkeletonBuilder`) and generates SQL candidates via Spring AI (`SpringAiSqlCandidateGenerator`).
  * Enforces AST, scope, metadata, aggregation, contribution-denominator, and `EXPLAIN` planning guards (`AnalyticalSqlAstValidator`, `ExistingSqlValidationGateway`, `PostgresDialectAdapter`, `AdaptiveSqlOrchestrator`).
  * Manages human-in-the-loop proposals and reconciliation (`SemanticApprovalService`, `SemanticBootstrapService`, `SemanticDefinitionReconciliationService`).
* **Dashboard, Files & Insights (`service/`, `tool/`, `model/`)**
  * Assembles KPI, chart, and table layouts (`DashboardDataAssembler`, `VisualizationDecisionEngine`, `LayoutAgentService`), generates insights (`InsightGeneratorService`), and handles CSV/Excel/file exports (`FileController`, `ExcelSchemaExtractor`, `CsvSchemaExtractor`).

## Tech Stack

* **Java:** 17
* **Framework:** Spring Boot `3.3.8`, Spring Data JPA, Spring JDBC, Spring Web, Spring Validation
* **AI & SQL:** Spring AI (`1.0.3` property / `1.0.0` BOM) with Ollama starter & MCP Server WebMVC, JSqlParser `5.0`
* **Databases & Files:** PostgreSQL JDBC driver, Apache POI (`5.4.1`), Commons CSV (`1.10.0`), Lombok
* **Build Tool:** Maven (`mvnw` / `mvnw.cmd`)

## Prerequisites

* JDK 17+
* PostgreSQL (business datasource + learning/semantic store datasource, unless configured to share via `dashboard.adaptive.use-primary-learning-store=true`)
* Local Ollama instance (or configured Spring AI model provider)

## Configuration (`src/main/resources/application.yaml`)

Key properties referenced by the codebase include:

* Primary business JDBC datasource (`spring.datasource.*`)
* Learning/semantic store datasource (`dashboard.learning.datasource.*`, Hikari settings, or `dashboard.adaptive.use-primary-learning-store`)
* Adaptive SQL controls:
  * `dashboard.adaptive.enabled`
  * `dashboard.adaptive.default-connection`
  * `dashboard.adaptive.allowed-connections`
  * `dashboard.adaptive.max-attempts`
  * `dashboard.adaptive.require-all-calculation-expressions`
  * `Semantic bootstrap controls:
  * `dashboard.semantic.bootstrap.enabled`
  * `dashboard.semantic.expression-bootstrap.enabled`
  * `dashboard.semantic.expression-bootstrap.max-proposals-per-request`

## Running & Testing

```bash
# Run the application
./mvnw spring-boot:run

# Run unit tests
./mvnw test

# Package JAR
./mvnw clean package
