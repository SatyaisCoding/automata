# Automata: Autonomous Bug-to-PR Engineering Platform

Automata is an autonomous software engineering platform designed to ingest production incident reports, coordinate specialized multi-agent workflows, generate syntactically and semantically verified code patches in isolated sandboxes, and submit atomic draft pull requests with zero human intervention.

Designed under distributed systems principles, the platform decouples webhook ingestion from execution, enforces cluster-wide single-flight idempotency, executes all compilation and testing within ephemeral throwaway scratch workspaces, and closes the loop on AI hallucinations via compiler-driven self-healing.

---

## Architectural Invariants

| Dimension | Guarantee | Implementation Mechanism |
| :--- | :--- | :--- |
| **Ingestion Latency** | $< 35\text{ms}$ webhook response | Ingestion decoupled via Java 21 Virtual Threads (`VirtualThreadPerTaskExecutor`); returns `HTTP 202 Accepted`. |
| **Execution Idempotency** | Exactly-once job dispatch | Cluster-wide atomic lease lock via Redis `SET key jobId NX EX 900` with graceful in-memory concurrent fallback. |
| **Host Disk Isolation** | Zero host filesystem mutation | Patches applied exclusively inside ephemeral scratch directories (`/tmp/automata-workspaces/{jobId}/`) with `AutoCloseable` recursive cleanup. |
| **Execution Security** | Network-isolated & credential-stripped | Tier 1: Rootless Docker (`--network none`, memory/CPU cgroups). Tier 2: ProcessBuilder with zero-trust environment credential sanitization. |
| **Patch Soundness** | 3-tier gated verification | Gate 1 (AST syntax) &rarr; Gate 2 (Ephemeral compiler sandbox) &rarr; Gate 3 (Static security/quality review). |
| **Resilience & Fallback** | Zero-downtime model failover | Dual-model client chain: Google Gemini (primary reasoning) &rarr; Groq Llama-3.3-70B (sub-second recovery) &rarr; Deterministic offline Mock. |

---

## Table of Contents

1. [System Architecture](#system-architecture)
2. [Data Flow Specifications](#data-flow-specifications)
3. [Core Subsystems & Design Principles](#core-subsystems--design-principles)
   - [Asynchronous Ingestion & Concurrency](#asynchronous-ingestion--concurrency)
   - [Distributed Idempotency Engine](#distributed-idempotency-engine)
   - [Ephemeral Scratch Sandboxing](#ephemeral-scratch-sandboxing)
   - [Compiler-in-the-Loop Self-Healing](#compiler-in-the-loop-self-healing)
   - [Multi-Agent Orchestration Pipeline](#multi-agent-orchestration-pipeline)
   - [Persistent Incident Memory](#persistent-incident-memory)
4. [Technology Stack](#technology-stack)
5. [Project Layout & Service Boundaries](#project-layout--service-boundaries)
6. [Configuration Reference](#configuration-reference)
7. [API Specification & Wire Protocols](#api-specification--wire-protocols)
8. [Local Development & Verification Runbook](#local-development--verification-runbook)
9. [Production Reliability & Failure Modes](#production-reliability--failure-modes)

---

## System Architecture

```
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│                                         AUTOMATA SYSTEM                                         │
│                                                                                                 │
│  ┌───────────────────────────────────────────────────────────────────────────────────────────┐  │
│  │                              Next.js Control Plane (Port 3001)                            │  │
│  │   ┌─────────────────────┐       ┌───────────────────────┐       ┌─────────────────────┐   │  │
│  │   │ Ticket Submission   │       │ Real-Time SSE Stream  │       │ Patch Diff & Review │   │  │
│  │   └──────────┬──────────┘       └───────────▲───────────┘       └─────────────────────┘   │  │
│  └──────────────┼──────────────────────────────┼─────────────────────────────────────────────┘  │
│                 │ POST /webhook (<35ms)        │ GET /api/jobs/{id} + SSE                        │
│  ┌──────────────▼──────────────────────────────┴─────────────────────────────────────────────┐  │
│  │                           Spring Boot Core Engine (Port 9095)                             │  │
│  │                                                                                           │  │
│  │  JiraWebhookController / GitHubIssueController                                            │  │
│  │        │                                                                                  │  │
│  │        ├──► IdempotencyService ◄──► Redis Cluster (SET NX EX)                             │  │
│  │        │     (Rejects concurrent duplicates with HTTP 409 Conflict)                       │  │
│  │        │                                                                                  │  │
│  │        ▼                                                                                  │  │
│  │  IncidentQueueService (Java 21 Virtual Threads Task Executor)                              │  │
│  │        │  (Non-blocking background execution; immediate HTTP 202 acknowledgment)          │  │
│  │        ▼                                                                                  │  │
│  │  JiraWebhookService (Workflow Orchestrator)                                               │  │
│  │        │                                                                                  │  │
│  │        ├──► LocalMemoryService (Semantic caching via memory.json)                         │  │
│  │        ├──► CodeContextService (Target repo tree analysis & symbol scoring)               │  │
│  │        │                                                                                  │  │
│  │        ▼                                                                                  │  │
│  │  ┌─────────────────────────────────────────────────────────────────────────────────────┐  │  │
│  │  │                         Multi-Agent Reasoning Pipeline                              │  │  │
│  │  │  InvestigatorAgent ──► PlannerAgent ──► FallbackAiService (Gemini / Groq)           │  │  │
│  │  │        ▲                      ▲               │                                     │  │  │
│  │  │        │                      │               ▼                                     │  │  │
│  │  │  RcaAgent ◄── ReviewerAgent ◄─┴── RecoveryAgent (3x Self-Healing Iterations)         │  │  │
│  │  │                                       │                                             │  │  │
│  │  │                                       ▼                                             │  │  │
│  │  │                             CompilerSandboxService                                  │  │  │
│  │  │                             ┌───────────────────────────────────┐                   │  │  │
│  │  │                             │ WorkspaceManager                  │                   │  │  │
│  │  │                             │ (Ephemeral /tmp Scratch Isolation)│                   │  │  │
│  │  │                             └─────────────────┬─────────────────┘                   │  │  │
│  │  │                                               ▼                                     │  │  │
│  │  │                             IsolatedProcessRunner                                   │  │  │
│  │  │                             ├─ Tier 1: Containerized Docker (--network none)        │  │  │
│  │  │                             └─ Tier 2: Zero-Trust Sanitized ProcessBuilder          │  │  │
│  │  └───────────────────────────────────────────────┬─────────────────────────────────────┘  │  │
│  │                                                  ▼                                        │  │
│  │  SafetyGuardService ◄────────────────────── GitHubService                                  │  │
│  │        │                                         │                                        │  │
│  │        ▼                                         ▼                                        │  │
│  │  AuditLogService ◄───────────────────────── JobController (Status & Diagnostics API)      │  │
│  └────────┬─────────────────────────────────────────┬────────────────────────────────────────┘  │
│           │                                         │                                           │
│  ┌────────▼─────────────────────────────────────────▼────────────────────────────────────────┐  │
│  │                                  External Infrastructure                                  │  │
│  │  ┌─────────────────────────────────┐           ┌──────────────────────────────────────┐   │  │
│  │  │ GitHub REST API v3              │           │ Inference Providers                  │   │  │
│  │  │ Branch / Commit Tree / Draft PR │           │ Google Gemini 1.5 + Groq Llama-3     │   │  │
│  │  │ Commit Status Checks API        │           │ (Dual-Model Failover Protocol)       │   │  │
│  │  └─────────────────────────────────┘           └──────────────────────────────────────┘   │  │
│  └───────────────────────────────────────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## Data Flow Specifications

### End-to-End Pipeline Data Flow

```mermaid
graph TD
    User[Incident Trigger / Webhook] -->|POST /api/webhook/jira| Gateway[JiraWebhookController]
    Gateway -->|Acquire Lock| Lock{Redis Idempotency}
    Lock -- Key Exists --> Reject[HTTP 409 Conflict]
    Lock -- Lock Acquired --> Queue[IncidentQueueService: Virtual Thread]
    Queue -->|HTTP 202 Accepted <35ms| User
    
    Queue --> Orchestrator[JiraWebhookService]
    Orchestrator -->|Keyword & Symbol Query| Memory[LocalMemoryService: memory.json]
    Orchestrator -->|Fetch Target Tree| Crawler[CodeContextService: GitHub API]
    
    Orchestrator --> Inv[InvestigatorAgent: Fault Isolation]
    Inv --> Plan[PlannerAgent: Repair Strategy]
    Plan --> AI[FallbackAiService: Gemini / Groq]
    
    AI --> Recovery[RecoveryAgent: Self-Healing Loop]
    Recovery --> Gate1[Gate 1: AST Syntax Validation]
    Gate1 -- Failure --> Recovery
    Gate1 -- Pass --> Gate2[Gate 2: Ephemeral Compiler Sandbox]
    Gate2 -- Compiler Error --> Recovery
    Gate2 -- Pass --> Gate3[Gate 3: ReviewerAgent: Security Audit]
    Gate3 -- Rejection --> Recovery
    
    Gate3 -- Approved --> Git[GitHubService: Branch & Commit Tree]
    Git --> Guard[SafetyGuardService: Path Traversal Check]
    Guard --> PR[Open Draft PR on GitHub]
    PR --> RCA[RcaAgent: Root Cause Analysis Report]
    RCA --> Audit[AuditLogService & LocalMemory Append]
```

---

## Core Subsystems & Design Principles

### Asynchronous Ingestion & Concurrency

Traditional webhook handlers execute long-running AI pipelines synchronously within the web servlet thread, causing timeouts against Jira and GitHub webhook servers (strict 10-second deadlines).

Automata decouples ingestion from execution:
1. **Immediate Acknowledgment:** `JiraWebhookController` and `GitHubIssueController` validate payload integrity, acquire single-flight distributed locks, assign a monotonic `jobId`, and dispatch work to `IncidentQueueService`.
2. **Virtual Thread Offloading:** Workloads run on Java 21 Virtual Threads (`Executors.newVirtualThreadPerTaskExecutor()`). Virtual threads allow hundreds of concurrent incident pipelines to execute without depleting JVM platform thread pools or blocking OS threads during I/O operations.
3. **Response Guarantee:** Ingestion endpoints return `HTTP 202 Accepted` in under $35\text{ms}$ containing execution identifiers and telemetry streaming endpoints.

### Distributed Idempotency Engine

In distributed incident management, webhook endpoints frequently experience duplicate deliveries due to network retries, proxy retransmissions, or duplicate alerts.

Automata enforces strict single-flight execution:
* **Storage Provider:** Redis key-value store using atomic `SET idempotency:ticket:{key} {jobId} NX EX 900` (15-minute lease TTL).
* **Guarantees:**
  * **Cluster-Wide Deduplication:** Multiple backend instances behind a load balancer share the Redis state. Only one node can process an issue concurrently.
  * **Deadlock Freedom:** If a node crashes mid-execution, the lease key automatically expires after 15 minutes, preventing permanent locking.
  * **In-Memory Resilience Fallback:** If the Redis cluster is unreachable during local testing or network partitions, `RedisIdempotencyService` automatically falls back to a thread-safe `ConcurrentHashMap` with TTL pruning.
* **Conflict Semantics:** Concurrent requests for an in-flight ticket receive an immediate `HTTP 409 Conflict` containing the active `jobId` and status query URL.

### Ephemeral Scratch Sandboxing

AI-generated code patches must never be executed or compiled directly inside the host application's working directory.

Automata provides true ephemeral workspace isolation:
1. **Throwaway Directory Provisioning:** `WorkspaceManager` provisions a distinct scratch directory per job under `/tmp/automata-workspaces/{jobId}/`.
2. **Selective Source Mirroring:** The baseline project is mirrored into the workspace, explicitly excluding build artifacts (`target/`, `dist/`), revision history (`.git/`), and dependencies (`node_modules/`), with an individual file cap of 10MB to ensure $<50\text{ms}$ workspace creation.
3. **Path Traversal Mitigation:** `EphemeralWorkspace.resolveSafely()` resolves all paths against the workspace root. Any attempt to write outside the boundary (e.g., `../../etc/passwd`) raises an immediate `SecurityException`.
4. **Two-Tier Process Isolation:**
   * **Tier 1 (Containerized Docker):** Executes inside a rootless Alpine container (`--network none`, memory capped to 512MB, 1.0 CPU limit). Guarantees zero data exfiltration and strict kernel cgroup limits.
   * **Tier 2 (Sanitized ProcessBuilder):** If Docker is unavailable, executes a local process with zero-trust environment scrubbing. Sensitive host variables matching `(?i).*(KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL|AUTH|PRIVATE|API_KEY).*` (`GITHUB_TOKEN`, `GEMINI_API_KEY`, etc.) are stripped from the child process environment.
5. **Deterministic Cleanup:** `EphemeralWorkspace` implements `AutoCloseable`. Upon exit from a `try-with-resources` block, the scratch directory is recursively deleted from disk, leaving a 0-byte footprint on the host system.

### Compiler-in-the-Loop Self-Healing

Large Language Models frequently introduce minor syntax errors, unbalanced braces, or incorrect type conversions. Automata enforces a deterministic 3-tier validation gate:

```
AI Generates Patch
        │
        ▼
[Gate 1] CodeValidatorService: Fast Syntax Gate (~0ms)
  - Brace / bracket / parenthesis balance check {} [] ()
  - Non-empty content and path safety verification
        │
   PASS │ FAIL ──► RecoveryAgent reformulates prompt with syntax errors (Attempts 1..3)
        ▼
[Gate 2] CompilerSandboxService: Ephemeral Sandbox (~1-10s)
  - WorkspaceManager creates isolated scratch directory
  - Patches applied strictly within ephemeral boundary
  - IsolatedProcessRunner executes compiler (mvn compile / npm build)
  - Clean AutoCloseable workspace deletion
        │
   PASS │ FAIL ──► Real javac/tsc compiler errors fed back to AI (Attempts 1..3)
        ▼
[Gate 3] ReviewerAgent: Quality & Security Gate
  - Static security audit (OWASP Top 10, SQL injection, hardcoded secrets)
  - Performance, code cleanliness, and maintainability scoring
        │
   PASS │ CHANGES REQUESTED ──► Reviewer feedback fed back to AI (Attempts 1..3)
        ▼
Commit Atomic Patch & Open GitHub Draft PR
```

If all 3 recovery attempts fail, the pipeline halts safely without polluting the host repository or creating an invalid pull request, and records an escalation in the audit trail.

### Multi-Agent Orchestration Pipeline

The system decomposes software remediation into discrete, single-responsibility agents:

* **InvestigatorAgent:** Parses incident descriptions, extracts stack traces and exception types, and cross-references against codebase symbols to form a fault hypothesis.
* **PlannerAgent:** Classifies the incident (bug fix, feature request, regression) and establishes an explicit repair strategy, defining target files and boundary constraints.
* **FallbackAiService:** High-throughput code generation engine routing through Google Gemini with automatic failover to Groq-hosted Llama-3.3-70B.
* **ReviewerAgent:** Performs automated peer review on proposed patches, verifying input sanitization, adherence to patterns, and absence of hardcoded tokens.
* **RecoveryAgent:** Executes the 3-iteration self-healing loop, contextualizing prompts based on the specific failure gate (syntax error vs. compiler log vs. reviewer feedback).
* **RcaAgent:** Synthesizes the end-to-end incident trajectory, authoring a Root Cause Analysis (RCA) report documenting fault triggers, patch rationale, and prevention advice.

### Persistent Incident Memory

Automata maintains an indexed incident store in `memory.json`. When a new incident is ingested:
1. `LocalMemoryService` tokenizes the incoming summary and error signatures.
2. It executes similarity matching against previously resolved incidents.
3. If a relevant past fix is found, the previous root cause and resolution pattern are injected into the prompt context, allowing the AI to converge on proven architectural fixes and avoid repeating failed approaches.

---

## Technology Stack

### Backend Infrastructure
* **Runtime:** Java 21 LTS (Oracle OpenJDK / Eclipse Temurin) with Project Loom Virtual Threads
* **Framework:** Spring Boot 3.3.0 (Web, Actuator, DevTools)
* **Coordination & Cache:** Spring Data Redis 3.3.0 (Lettuce driver)
* **Sandboxing:** Docker Engine (Tier 1 containerization) & Java ProcessBuilder (Tier 2 sanitized execution)
* **Build System:** Apache Maven 3.9+
* **Utilities:** Project Lombok, Jackson Databind, SLF4J / Logback

### AI Orchestration
* **Primary Model:** Google Gemini API (gemini-1.5-flash / gemini-1.5-pro)
* **Fallback Model:** Groq Cloud LPU (llama-3.3-70b-versatile, 250+ tokens/sec)
* **Offline / Testing Mode:** Deterministic MockAiService (zero token expenditure)

### Control Plane & Frontend
* **Framework:** Next.js 14 (App Router)
* **UI Library:** React 18
* **Type System:** TypeScript 5
* **Telemetry:** Server-Sent Events (SSE) streaming real-time agent deliberations

---

## Project Layout & Service Boundaries

```
automata/
├── backend/
│   ├── pom.xml                                  # Maven dependencies and build configuration
│   └── src/
│       ├── main/
│       │   ├── java/com/automata/
│       │   │   ├── AutomataApplication.java     # Spring Boot application bootstrap
│       │   │   ├── controller/
│       │   │   │   ├── JiraWebhookController.java    # POST /api/webhook/jira (Async ingestion)
│       │   │   │   ├── GitHubIssueController.java    # POST /api/webhook/github (HMAC verification)
│       │   │   │   ├── JobController.java            # GET /api/jobs/{id} & diagnostics
│       │   │   │   └── SseController.java            # GET /api/stream/logs (Telemetry stream)
│       │   │   ├── model/
│       │   │   │   ├── AgentReports.java        # Structured report schemas (RCA, Review, Recovery)
│       │   │   │   ├── CompilationResult.java   # Compiler execution telemetry DTO
│       │   │   │   ├── FileChange.java          # Atomic file patch model
│       │   │   │   ├── JiraTicket.java          # Inbound ticket entity
│       │   │   │   ├── JobStatus.java           # Job lifecycle state model
│       │   │   │   └── ValidationResult.java    # Syntax gate evaluation DTO
│       │   │   └── service/
│       │   │       ├── JiraWebhookService.java  # Core end-to-end workflow orchestrator
│       │   │       ├── GitHubService.java       # GitHub Git Data API (Branches, Trees, PRs)
│       │   │       ├── CodeContextService.java  # Repository tree crawler & relevance scoring
│       │   │       ├── CodeValidatorService.java# Fast syntax validation gate
│       │   │       ├── CompilerSandboxService.java# Compiler-in-the-Loop sandbox coordinator
│       │   │       ├── SafetyGuardService.java  # Path validation & write boundary defense
│       │   │       ├── LocalMemoryService.java  # Persistent incident memory cache (memory.json)
│       │   │       ├── AuditLogService.java     # Structured JSON audit logging
│       │   │       ├── ErrorExtractor.java      # Stack trace and exception signature parser
│       │   │       ├── queue/
│       │   │       │   ├── IncidentQueueService.java # Virtual thread worker pool executor
│       │   │       │   └── IncidentTask.java         # Immutable incident job descriptor
│       │   │       ├── idempotency/
│       │   │       │   ├── IdempotencyService.java   # Distributed lease contract
│       │   │       │   └── RedisIdempotencyService.java # Redis SET NX EX implementation
│       │   │       ├── sandbox/
│       │   │       │   ├── EphemeralWorkspace.java   # AutoCloseable scratch workspace
│       │   │       │   ├── WorkspaceManager.java     # Workspace lifecycle & baseline mirroring
│       │   │       │   ├── IsolatedProcessRunner.java# Two-tier execution runner (Docker / PB)
│       │   │       │   └── ProcessExecutionResult.java# Process execution telemetry DTO
│       │   │       ├── agent/
│       │   │       │   ├── InvestigatorAgent.java    # Fault isolation agent
│       │   │       │   ├── PlannerAgent.java         # Fix strategy classification agent
│       │   │       │   ├── ReviewerAgent.java        # Security and quality audit agent
│       │   │       │   ├── RecoveryAgent.java        # Self-healing feedback loop agent
│       │   │       │   └── RcaAgent.java             # Post-mortem root cause analysis agent
│       │   │       └── ai/
│       │   │           ├── FallbackAiService.java    # Dual-provider failover coordinator
│       │   │           ├── GeminiAiService.java      # Google Gemini client implementation
│       │   │           ├── GroqAiService.java        # Groq Llama-3 client implementation
│       │   │           └── MockAiService.java        # Deterministic offline mock engine
│       │   └── resources/
│       │       └── application.properties       # Environment mappings and subsystem config
│       └── test/
│           └── java/com/automata/
│               ├── controller/
│               │   └── JiraWebhookControllerTest.java # Ingestion, async 202, and 409 conflict tests
│               ├── idempotency/
│               │   └── IdempotencyServiceTest.java     # Redis lock lease and fallback tests
│               ├── queue/
│               │   └── IncidentQueueServiceTest.java   # Virtual thread background execution tests
│               └── sandbox/
│                   ├── EphemeralWorkspaceTest.java     # Path traversal and AutoCloseable tests
│                   ├── WorkspaceManagerTest.java       # Baseline mirroring and exclusion tests
│                   ├── IsolatedProcessRunnerTest.java  # Environment credential stripping tests
│                   └── CompilerSandboxServiceTest.java # Zero host mutation compiler tests
├── frontend/
│   ├── app/                                     # Next.js App Router components and pages
│   ├── package.json                             # Node.js dependencies
│   └── tsconfig.json                            # TypeScript configuration
├── memory.json                                  # Indexed incident memory store
└── README.md                                    # System documentation
```

---

## Configuration Reference

The application resolves configuration from environment variables with safe development defaults:

| Variable | Type | Default | Description |
| :--- | :--- | :--- | :--- |
| `SERVER_PORT` | Integer | `9095` | HTTP port for the Spring Boot backend service. |
| `USE_MOCK_AI` | Boolean | `false` | When `true`, routes all code generation to `MockAiService` ($0 cost, offline). |
| `GEMINI_API_KEY` | String | *Empty* | API key for Google Gemini (primary model). |
| `GROQ_API_KEY` | String | *Empty* | API key for Groq Cloud (fallback model: Llama-3.3-70B). |
| `GITHUB_TOKEN` | String | *Empty* | GitHub Personal Access Token (PAT) with `repo` scope. |
| `GITHUB_OWNER` | String | *Empty* | Target GitHub organization or user account. |
| `GITHUB_REPO` | String | *Empty* | Target GitHub repository name for pull requests. |
| `GITHUB_DEFAULT_BRANCH` | String | `main` | Base branch against which draft PRs are created. |
| `GITHUB_WEBHOOK_SECRET` | String | *Empty* | HMAC-SHA256 secret to verify incoming GitHub webhook signatures. |
| `JIRA_WEBHOOK_SECRET` | String | *Empty* | Shared secret parameter required to authorize incoming Jira webhooks. |
| `REDIS_HOST` | String | `localhost` | Hostname of the Redis coordination cluster. |
| `REDIS_PORT` | Integer | `6379` | Port of the Redis coordination cluster. |
| `AUTOMATA_REDIS_ENABLED` | Boolean | `true` | If `false`, bypasses Redis and forces in-memory idempotency. |
| `AUTOMATA_IDEMPOTENCY_TTL_MINUTES`| Integer | `15` | Distributed lease expiration window in minutes. |
| `AUTOMATA_COMPILER_ENABLED` | Boolean | `true` | Enables Gate 2 compiler validation. |
| `AUTOMATA_COMPILER_TIMEOUT` | Integer | `60` | Maximum compilation execution deadline in seconds. |
| `AUTOMATA_COMPILER_RUN_TESTS` | Boolean | `false` | When `true`, runs `mvn test` instead of `mvn compile`. |
| `AUTOMATA_SANDBOX_DOCKER_ENABLED` | Boolean | `false` | Enables Tier 1 containerized Docker sandboxing. |
| `AUTOMATA_SANDBOX_WORKSPACE_DIR` | String | *System Tmp* | Custom base directory for ephemeral workspaces. |
| `AUTOMATA_SANDBOX_CLEANUP` | Boolean | `true` | When `true`, guarantees recursive scratch directory deletion on exit. |
| `AUTOMATA_SANDBOX_MAX_MEMORY_MB` | Integer | `512` | Memory ceiling allocated to compiler subprocess or container. |
| `AUTOMATA_SANDBOX_CPU_LIMIT` | Double | `1.0` | CPU core allocation limit for containerized execution. |

---

## API Specification & Wire Protocols

### POST `/api/webhook/jira`
Ingests Jira incident webhooks. Evaluates idempotency and returns immediately with `HTTP 202 Accepted` while dispatching processing to a background virtual thread.

**Headers:**  
`Content-Type: application/json`

**Query Parameters:**  
* `secret` (String, optional): Shared secret token for webhook authorization.  
* `model` (String, optional): AI provider override (`gemini` or `groq`).  
* `sync` (Boolean, optional): When `true`, blocks execution until PR creation (legacy compatibility). Default is `false`.

#### Request Schema
```json
{
  "issue": {
    "key": "PROD-1234",
    "fields": {
      "summary": "NullPointerException in PaymentService.processPayment",
      "description": "java.lang.NullPointerException at com.example.service.PaymentService.processPayment(PaymentService.java:42)",
      "priority": {
        "name": "High"
      }
    }
  }
}
```

#### Response: Asynchronous Processing (`HTTP 202 Accepted`)
```json
{
  "status": "accepted",
  "message": "Incident accepted. Processing asynchronously on virtual thread worker.",
  "jobId": "job-PROD-1234-1718900000",
  "ticketKey": "PROD-1234",
  "statusUrl": "/api/jobs/job-PROD-1234-1718900000",
  "streamUrl": "/api/stream/logs?jobId=job-PROD-1234-1718900000"
}
```

#### Response: Single-Flight Duplicate Rejection (`HTTP 409 Conflict`)
```json
{
  "status": "already_processing",
  "message": "Ticket PROD-1234 is already currently being processed.",
  "ticketKey": "PROD-1234",
  "activeJobId": "job-PROD-1234-1718900000",
  "statusUrl": "/api/jobs/job-PROD-1234-1718900000"
}
```

---

### POST `/api/webhook/github`
Ingests GitHub issue creation events (`action: "opened"`). Verifies cryptographic signatures, validates idempotency, and enqueues background remediation.

**Headers:**  
`X-Hub-Signature-256: sha256={hmac_sha256_hex_digest}`

#### Request Schema
```json
{
  "action": "opened",
  "issue": {
    "id": 987654321,
    "number": 88,
    "title": "ArrayIndexOutOfBoundsException in UserMapper",
    "body": "java.lang.ArrayIndexOutOfBoundsException: Index 3 out of bounds for length 2 at UserMapper.java:18"
  }
}
```

---

### GET `/api/jobs/{jobId}`
Queries the execution lifecycle state and metadata for an asynchronous incident job.

#### Response (`HTTP 200 OK`)
```json
{
  "jobId": "job-PROD-1234-1718900000",
  "ticketKey": "PROD-1234",
  "status": "COMPLETED",
  "source": "Jira",
  "createdAt": "2026-11-23T11:00:00Z",
  "updatedAt": "2026-11-23T11:01:42Z",
  "prUrl": "https://github.com/owner/repo/pull/105",
  "result": {
    "status": "ai_generated",
    "pr_url": "https://github.com/owner/repo/pull/105",
    "pr_number": 105,
    "filesChangedList": ["src/main/java/com/example/service/PaymentService.java"],
    "recoveryReport": {
      "totalAttemptsUsed": 1,
      "validationMode": "compiler",
      "strategy": "Compiler-in-the-Loop"
    }
  }
}
```

---

### GET `/api/jobs/diagnostics/idempotency`
System health check verifying the distributed lock engine status.

#### Response (`HTTP 200 OK`)
```json
{
  "idempotencyProvider": "REDIS_DISTRIBUTED",
  "redisConnected": true,
  "cost": "$0.00 (Local / Open-Source)"
}
```

---

## Local Development & Verification Runbook

### Prerequisites
* Java JDK 21+ (`java -version`)
* Apache Maven 3.8+ (`mvn -version`)
* Node.js 18+ & npm (`node -v`)
* Local Redis instance (optional; in-memory fallback engages automatically if absent)

### 1. Build and Run Backend Test Suite
The test suite validates asynchronous ingestion, distributed idempotency leases, path traversal blocking, environment secret scrubbing, and zero-host-mutation compiler checks:

```bash
cd backend
mvn clean test
```

Expected output:
```text
Results:
Tests run: 15, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

### 2. Configure Environment Parameters
Create `backend/.env` or export environment variables in your active shell:

```bash
# Offline $0 verification mode (no API keys required)
export USE_MOCK_AI=true

# GitHub credentials for live pull request creation
export GITHUB_TOKEN=ghp_yourPersonalAccessTokenHere
export GITHUB_OWNER=yourGitHubOrgOrUsername
export GITHUB_REPO=yourTargetRepositoryName
export GITHUB_DEFAULT_BRANCH=main

# Real AI inference (optional)
export GEMINI_API_KEY=yourGoogleGeminiKey
export GROQ_API_KEY=yourGroqCloudKey
```

### 3. Start Core Engine
```bash
cd backend
mvn spring-boot:run
```
The service initializes on port `9095`.

### 4. Start Next.js Control Plane
In a separate terminal:
```bash
cd frontend
npm install
npm run dev
```
Access the control dashboard at `http://localhost:3001`.

---

## Production Reliability & Failure Modes

### 1. Ingestion Webhook Storms
* **Failure Scenario:** An upstream monitoring system generates hundreds of duplicate webhooks during a cascading outage.
* **Mitigation:** The edge controller acquires a distributed Redis lock atomically via `SET NX EX`. Exactly one worker thread handles the ticket; all subsequent redundant requests are shed in $<15\text{ms}$ with `HTTP 409 Conflict`.

### 2. JVM Crash During Compilation
* **Failure Scenario:** The backend JVM crashes, runs out of memory, or is killed by an orchestration monitor while compiling AI-generated patches.
* **Mitigation:** Because all compilation takes place inside an ephemeral directory (`/tmp/automata-workspaces/{jobId}/`), the host application directory is **never mutated**. On reboot, temporary directories are cleared by OS temp cleaners, leaving the production working tree untouched.

### 3. Malicious Path Traversal Attacks
* **Failure Scenario:** A hostile ticket description prompts the AI to generate a patch targeting `../../../../etc/shadow` or `.ssh/id_rsa`.
* **Mitigation:** `EphemeralWorkspace.resolveSafely()` canonicalizes the target path and verifies `target.startsWith(workspaceDir)`. If the path attempts to escape the scratch directory, it throws a `SecurityException`, aborting the pipeline before disk access occurs.

### 4. Third-Party Model Outages & Rate Limits
* **Failure Scenario:** Google Gemini returns `HTTP 429 Too Many Requests` or `HTTP 503 Service Unavailable`.
* **Mitigation:** `FallbackAiService` catches the exception and immediately re-routes the structured prompt to Groq Cloud (Llama-3.3-70B), achieving sub-second failover with zero analyst impact.

---

*Maintained by Satya Prakash. Designed for automated production incident engineering.*
