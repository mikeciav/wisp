# Wisp Milestone 1 (Happy Path) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. **Not test-first:** TDD is not used. In each task, write the code, then the listed tests, then run them. Don't invoke the test-driven-development skill. The tests are still required.

**Goal:** A running Wisp service that picks up ready issues from either trigger, runs Claude Code on them in a sandboxed workspace, and either opens a PR, hands the issue back, or pauses at 90% subscription usage and resumes on its own.

**Architecture:** One Spring Boot app (one module, one deployable) with two Temporal workers in the same process: `wisp` (workflows plus GitHub/git/notify/usage activities) and `wisp-agent` (setup, agent run and summary only, capped at 2 concurrent). A Temporal Schedule starts `PollWorkflow` every 2 minutes, and that workflow starts one `IssueWorkflow` per eligible issue. The agent only edits files and runs commands. Every outward action is a Java activity method.

**Tech Stack:** Java 25, Maven (wrapper), Spring Boot 3.5.16, `io.temporal:temporal-spring-boot-starter` 1.42.0, and Jackson 2 and SnakeYAML (both already on the classpath). Tests use JUnit 5, AssertJ and Mockito (via `spring-boot-starter-test`) plus Temporal's testing module, and the JDK's `HttpServer` stands in for HTTP APIs. Also the `git` CLI, the `claude` CLI pinned at 2.1.341, ntfy, and Docker Compose.

**Spec:** `docs/superpowers/specs/2026-12-09-wisp-design.md`. Read it first. This plan covers its milestone 1 only. Milestones 2 and 3 (the review loop, containers and secret providers) get their own plans.

## Global Constraints

- Package root: `dev.mikeciav.wisp`. Source root: `src/main/java/dev/mikeciav/wisp/`. Tests: `src/test/java/dev/mikeciav/wisp/`.
- Java 25. On the development Mac, JDK 25 is Homebrew's `openjdk@25`, at `JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home` (the default `java` is 17). Set `maven.compiler.release=25`, and add a `maven-enforcer-plugin` `requireJavaVersion [25,)` rule so a build on the wrong JDK fails loudly.
- **Dependencies: only what this milestone needs, reuse before adding, and no version mismatches.**
  - The parent is `spring-boot-starter-parent` **3.5.16**, so Boot's BOM manages every shared version. That means one Jackson (2.x as managed by Boot 3.5.16, currently 2.21.4), one JUnit, one Mockito.
  - Spring Boot 4.x is out: the Temporal starter supports only Boot 2.7/3.x, and Boot 4 moves to Jackson 3, while the Temporal SDK uses Jackson 2.
  - The only declared dependencies in M1 are `spring-boot-starter`, `io.temporal:temporal-spring-boot-starter:1.42.0`, `spring-boot-starter-test` (test) and `io.temporal:temporal-testing` (test, version from `temporal-bom` 1.42.0 imported in `dependencyManagement`).
  - Nothing else gets added without updating this list. HTTP uses `java.net.http.HttpClient`. JSON uses the Jackson that's already present. YAML uses SnakeYAML from `spring-boot-starter`. HTTP stubs in tests use `com.sun.net.httpserver.HttpServer`. No web starter, no Lombok, no extra HTTP or JSON libraries.
  - Known transitive weight: the Temporal starter declares `temporal-testing` (and its test server) at compile scope, but our pom keeps it test-only because our explicit test-scoped declaration wins, so only OpenTracing comes along in compile scope. Leave it - excluding them risks breaking the starter's auto-configuration - but don't add anything on top.
  - After Task 1, run `./mvnw dependency:tree` and check there's a single version of `jackson-databind`, `guava` and `micrometer-core`.
- All git work goes through the `git` CLI. **No JGit.** Never assume 40-character object IDs. Repos may be SHA-256, and test repos are created with `--object-format=sha256`.
- The agent never commits, pushes, or calls GitHub. Only Java activities do.
- No GitHub token ever appears in a process's argv or in the agent's environment. Pass git auth through the `GIT_CONFIG_COUNT`/`GIT_CONFIG_KEY_n`/`GIT_CONFIG_VALUE_n` env vars of the git process only.
- Wisp refuses to start if `ANTHROPIC_API_KEY` is set in its own environment.
- **GitHub API: REST only**, including Projects v2, which uses the `/users/{user}/projectsV2/...` REST endpoints. **One exception:** marking a draft PR ready for review has no REST endpoint, so `GitHubGateway.markReadyForReview` sends the single GraphQL mutation `markPullRequestReadyForReview`. Nothing else uses GraphQL.
- **Hand-back with changes:** when the agent reports `blocked` and made changes, Wisp pushes them and opens a draft PR titled `[In Progress] <issue title>` with `Closes #<n>` in the body, plus the usual hand-back comment. A later run that finishes reuses that PR: new title, new body, marked ready for review.
- Labels: `claude:auto`, `claude:working`, `claude:needs-human`, `claude:paused`.
- Project statuses come from config, with defaults `Ready for Claude`, `In progress`, `In review`, `Needs human`, `Done`.
- Workflow ID: `issue:<owner>/<repo>#<n>`. Branch: `wisp/issue-<n>`. Schedule ID: `wisp-poll`.
- Task queues: `wisp` and `wisp-agent`, with `wisp-agent` max concurrent activities = `wisp.agent.max-concurrent` (default 2).
- Defaults: poll every `2m`, agent run timeout `90m`, heartbeat timeout `5m`, agent attempts `2`, `usage-pause-at` `0.90`, `auto-resume` `true`, `max-handbacks` `3`. Resume margin after `resetsAt`: `2m`.
- Every comment Wisp posts starts with a marker line `<!-- wisp:<type>[ key=value]* -->`. Types: `handback`, `waiting-on`, `limit-reached`, `infra-failure`, `paused`, `reply`.
- Secret scanning in M1 covers the known values: every account's GitHub token and Claude token. A leak is a non-retryable `ApplicationFailure` with type `SecretLeak`, and its message names the secret, never the value.
- Commits must not contain `Co-Authored-By` lines. Work on branch `m1-happy-path`, not `main`.
- Wisp runs as root inside its container (it needs `setpriv` to switch users). The agent and `setup` run as the unprivileged user `agent`. This replaces the spec's "wisp user" wording.

## Review Focus

1. **An issue matched by both triggers in one poll:** one `Candidate` with both signals, and one workflow started. Pinned in Task 12 (`findCandidatesMergesBothTriggersIntoOneCandidate`).
2. **A poll that finds an issue whose workflow is already running** (e.g. someone dragged the card back to Ready mid-run): `startIssueWorkflow` swallows `WorkflowExecutionAlreadyStarted`, with no second run and no error. Pinned in Task 14.
3. **Claude exits without a valid result file, or crashes:** the run fails, Temporal retries once, then the issue gets an `infra-failure` hand-back and is never left "In progress". Pinned in Tasks 9 and 13.
4. **Wisp restarts mid-run:** the retried attempt calls `prepareWorkspace` again on a dirty, existing worktree, and gets a clean one. Pinned in Task 7.
5. **The agent's summary or handback text contains a token value:** nothing with the value is posted. The issue gets a generic `infra-failure` hand-back naming the secret. Pinned in Tasks 12 and 13.

---

## File Structure

```
pom.xml, mvnw, .mvn/wrapper/…, .gitignore
Dockerfile, compose.yaml, config/application-example.yml, docs/running.md
src/main/java/dev/mikeciav/wisp/
  WispApplication.java
  config/    WispProperties.java, AccountProperties.java, ProjectProperties.java,
             AccountRegistry.java, StartupGuard.java
  model/     IssueRef.java, TriggerSignal.java, Candidate.java, WorkStatus.java,
             IssueComment.java, Blocker.java, IssueContext.java, RepoConfig.java,
             Workspace.java, AgentRequest.java, AgentStatus.java, AgentOutcome.java,
             UsageSnapshot.java, Eligibility.java, IssueWorkflowInput.java, IssueResult.java
  safety/    Marker.java, MarkerType.java, Markers.java, SecretScanner.java, SecretLeak.java
  github/    GitHubGateway.java, HttpGitHubGateway.java,
             ProjectMeta.java, GitHubActivities.java, GitHubActivitiesImpl.java
  git/       GitCli.java, GitActivities.java, GitActivitiesImpl.java
  agent/     StreamEvent.java, StreamJsonParser.java, UsageTracker.java, Sandbox.java,
             SetprivSandbox.java, NoSandbox.java, ClaudeCliRunner.java, PromptBuilder.java,
             AgentActivities.java, AgentActivitiesImpl.java,
             UsageActivities.java, UsageActivitiesImpl.java
  notify/    NotifyActivities.java, LogNotifyActivities.java (NtfyClient.java, NotifyActivitiesImpl.java in deferred Task 20)
  workflow/  IssueWorkflow.java, IssueWorkflowImpl.java, PollWorkflow.java,
             PollWorkflowImpl.java, PollActivities.java, PollActivitiesImpl.java,
             ActivityStubs.java, SearchAttrs.java
  temporal/  TemporalWorkers.java, ScheduleBootstrap.java
src/main/resources/application.yml, prompts/issue.md, prompts/summarize.md
src/test/… mirrors main; src/test/resources/fake-claude/*.sh, stream/*.jsonl
```

---

### Task 1: Project skeleton

**Files:**
- Create: `pom.xml`, the Maven wrapper (`mvnw`, `.mvn/`), `.gitignore`, `src/main/java/dev/mikeciav/wisp/WispApplication.java`, `src/main/resources/application.yml`
- Test: `src/test/java/dev/mikeciav/wisp/WispApplicationTest.java`

**Interfaces:**
- Produces: a buildable project. `./mvnw test` is the command every later task uses (with `JAVA_HOME` pointing at JDK 25).

- [ ] **Step 1:** Create the branch `m1-happy-path` from `main`. Generate the wrapper with `mvn -N wrapper:wrapper`. Then write `pom.xml`:
  - parent `org.springframework.boot:spring-boot-starter-parent:3.5.16`
  - `groupId` `dev.mikeciav`, `artifactId` `wisp`
  - `<java.version>25</java.version>`
  - `temporal-bom` 1.42.0 imported in `dependencyManagement`
  - exactly the four dependencies in Global Constraints
  - `spring-boot-maven-plugin` and `maven-enforcer-plugin` (`requireJavaVersion [25,)`)

  Ignore `target/` and `*.env`. Then run `./mvnw dependency:tree`. Expected: one version each of `jackson-databind`, `guava` and `micrometer-core`.
- [ ] **Step 2: Write the test.** `WispApplicationTest.contextLoads()` is a `@SpringBootTest(properties = "spring.temporal.connection.target=local")` test with an empty body. Wisp builds its own workers in Task 15, so make sure the starter doesn't create or start any. That's the default unless `spring.temporal.workers` or `workers-auto-discovery` is configured, so leave both unset.
- [ ] **Step 3:** Add `WispApplication` (`@SpringBootApplication`, `@ConfigurationPropertiesScan`).
- [ ] **Step 4:** Run `./mvnw test`. Expected: PASS (the enforcer passes on Java 25).
- [ ] **Step 5: Commit** with `git add -A && git commit -m "chore: Maven + Spring Boot + Temporal skeleton"`.

---

### Task 2: Config, accounts and startup guard

**Files:**
- Create: `config/WispProperties.java`, `config/AccountProperties.java`, `config/ProjectProperties.java`, `config/AccountRegistry.java`, `config/StartupGuard.java`, `config/application-example.yml` (repo root)
- Test: `config/AccountRegistryTest.java`, `config/StartupGuardTest.java`

**Interfaces:**
- Produces:
  - `@ConfigurationProperties("wisp") record WispProperties(Duration pollInterval, Map<String, AccountProperties> accounts, Agent agent, Retries retries, Ntfy ntfy, Paths paths)`, with nested records:
    - `Agent(int maxConcurrent, Duration runTimeout, Duration heartbeatTimeout, double usagePauseAt, boolean autoResume, String sandbox /* "setpriv" | "none" */, String claudeBinary)`
    - `Retries(int maxHandbacks)`
    - `Ntfy(String baseUrl)`
    - `Paths(Path repos, Path work, Path agentHomes)`
  - `record AccountProperties(Path githubTokenFile, Path claudeTokenFile, String ntfyTopic, List<String> repos, ProjectProperties project /* nullable */)`
  - `record ProjectProperties(String owner, int number, String statusField, Map<WorkStatus, String> statuses)`. Its defaults are the five names in Global Constraints. `WorkStatus` is defined here in `model/` as `enum WorkStatus { READY, IN_PROGRESS, IN_REVIEW, NEEDS_HUMAN, DONE }`.
  - `AccountRegistry` (Spring bean):
    - `String accountFor(String repoFullName)` throws `IllegalArgumentException` if the repo isn't allowlisted
    - `List<String> accountNames()`
    - `AccountProperties get(String account)`
    - `String githubToken(String account)` and `String claudeToken(String account)`, both trimmed file contents
    - `Map<String,String> namedSecretValues()`, which returns every account's tokens as name to value (for example "mike github token")
  - `StartupGuard.check(Map<String,String> env, WispProperties props)` throws `IllegalStateException`. Run it during context refresh (a bean's `@PostConstruct`), with the env injected via a `GuardEnv` bean that defaults to `System.getenv()`, so it fails before any `ApplicationRunner` (e.g. Task 15's `ScheduleBootstrap`) runs.

- [ ] **Step 1:** Implement the records, the registry and the guard. Copy the spec's config block, translated to the `accounts` shape, into `config/application-example.yml`.
- [ ] **Step 2: Write the tests.**
  - `AccountRegistryTest.mapsRepoToItsAccount`: accounts `mike` → `[mikeciav/wisp]` and `stacey` → `[some-org/team-app]`. Assert `accountFor("some-org/team-app")` is `"stacey"`.
  - `AccountRegistryTest.unknownRepoIsRejected`: `accountFor("x/y")` throws.
  - `AccountRegistryTest.readsTokensFromFilesTrimmed`: a temp file containing `"ghp_abc\n"` gives `"ghp_abc"`.
  - `StartupGuardTest.refusesAnthropicApiKey`: env `{ANTHROPIC_API_KEY: "x"}` throws with a message containing `ANTHROPIC_API_KEY`.
  - `StartupGuardTest.refusesRepoInTwoAccounts`: throws with a message naming the repo.
  - `StartupGuardTest.refusesMissingTokenFile`: throws, naming the account.
  - `StartupGuardTest.acceptsValidConfig`: doesn't throw.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: account config, registry and startup guard`.

---

### Task 3: Domain model, markers and secret scanner

**Files:**
- Create: all of `model/*` listed in the File Structure (except `WorkStatus`, which comes from Task 2), plus `safety/Marker.java`, `MarkerType.java`, `Markers.java`, `SecretScanner.java`, `SecretLeak.java`
- Test: `model/PayloadRoundTripTest.java`, `safety/MarkersTest.java`, `safety/SecretScannerTest.java`

**Interfaces:**
- Produces (all records unless noted; field order is binding):
  - `IssueRef(String owner, String repo, int number)` with `String repoFullName()`, `String workflowId()` (returns `"issue:" + owner + "/" + repo + "#" + number`) and `static IssueRef parse(String "owner/repo#n")`
  - `enum TriggerSignal { PROJECT, LABEL }`
  - `Candidate(IssueRef issue, String account, Set<TriggerSignal> signals)`
  - `IssueComment(long id, String authorLogin, String body, Instant createdAt)`
  - `Blocker(IssueRef issue, boolean open, String stateReason /* "completed" | "not_planned" | null */)`
  - `IssueContext(IssueRef issue, String title, String body, List<IssueComment> trustedComments, List<Blocker> notPlannedBlockers, String pauseSummary /* nullable */)`
  - `RepoConfig(String setup /* nullable */, boolean needsMilestone3)`
  - `Workspace(String path, String branch, String baseBranch, boolean continuedExistingBranch)`
  - `AgentRequest(String account, String workspacePath, String prompt, double usagePauseAt)`
  - `enum AgentStatus { DONE, BLOCKED, PAUSED }`
  - `AgentOutcome(AgentStatus status, String summary, String prTitle, String commitMessage, String handback, String sessionId, Instant resumeAt, String streamLogPath)`
  - `UsageSnapshot(double fiveHour, Instant fiveHourResetsAt, double sevenDay, Instant sevenDayResetsAt, boolean rejected, Instant observedAt)` with:
    - `boolean over(double threshold)`, which is true if either window is `>= threshold` or `rejected`
    - `Instant resumeAt(double threshold)`, the latest `resetsAt` among windows that are over the threshold (both, if `rejected`)
  - `Eligibility(Kind kind, List<IssueRef> openBlockers, int handbacks)` with `enum Kind { ELIGIBLE, BLOCKED, CAP_REACHED, NOT_OPTED_IN }`
  - `IssueWorkflowInput(Candidate candidate, int priorHandbacks, boolean autoResume, double usagePauseAt, Duration runTimeout, Duration heartbeatTimeout)`: workflows can't read Spring config, so the poller passes these in
  - `enum IssueResult { PR_OPENED, HANDED_BACK, UNCLAIMED, PAUSED_WAITING_FOR_HUMAN, HUMAN_TOOK_OVER }`
  - `enum MarkerType { HANDBACK, WAITING_ON, LIMIT_REACHED, INFRA_FAILURE, PAUSED, REPLY }`, whose wire names are the lower-case forms with `-` (e.g. `waiting-on`)
  - `Marker(MarkerType type, Map<String,String> attrs)`
  - `Markers.render(Marker)` returns the single marker line
  - `Markers.withMarker(Marker, String text)` returns the marker line + `\n` + text
  - `Markers.parse(String body)` returns `Optional<Marker>`, read from the first line only
  - `SecretScanner(Map<String,String> namedValues)` with `List<String> leakedNames(String text)`. Values shorter than 8 characters are ignored.
  - `SecretLeak`, a static factory `ApplicationFailure of(List<String> names)` that is non-retryable, with type `"SecretLeak"`; the names are also carried as the failure's details (`List<String>`).

- [ ] **Step 1:** Implement. Marker attribute values never contain spaces, so the format is `key=value` separated by single spaces.
- [ ] **Step 2: Write the tests.**
  - `PayloadRoundTripTest.recordsSurviveTemporalDataConverter`: for one populated instance of every record above, assert that `DefaultDataConverter.newDefaultInstance()` `toPayload` then `fromPayload` gives an equal object. This catches `Instant` and `Set` serialization problems early.
  - `MarkersTest.roundTrip`: `parse(withMarker(new Marker(HANDBACK, Map.of("attempt","2")), "text"))` equals that marker.
  - `MarkersTest.renderFormat`: `render(new Marker(WAITING_ON, Map.of("blocker","o/r#41")))` equals `"<!-- wisp:waiting-on blocker=o/r#41 -->"`.
  - `MarkersTest.ignoresMarkerNotOnFirstLine`: returns empty.
  - `SecretScannerTest.findsValueByName`: `{"mike github token": "ghp_0123456789"}` and the text `"x ghp_0123456789 y"` give `["mike github token"]`.
  - `SecretScannerTest.cleanTextHasNoLeaks`
  - `SecretScannerTest.shortValuesIgnored`
  - `UsageSnapshotTest.onlySevenDayOverResumesAtSevenDayReset`: 5h `0.5` and 7d `0.93` with a threshold of `0.9` gives the 7d `resetsAt`.
  - `UsageSnapshotTest.rejectedIsOverRegardless`
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS. If `Instant` fails the round trip, register `JavaTimeModule` on the data converter's `ObjectMapper` in a `DataConverter` bean, and use the same converter in the test.
- [ ] **Step 4: Commit** with `feat: domain model, comment markers, secret scanner`.

---

### Task 4: `.wisp.yml` parsing

**Files:**
- Create: `model/RepoConfig.java` (add a static parser)
- Test: `model/RepoConfigTest.java`

**Interfaces:**
- Produces: `static RepoConfig RepoConfig.parse(String yaml)`. `needsMilestone3` is true when `secrets` or `compose` is present. `image` alone is ignored in M1 (it only matters with containers). Malformed YAML throws `IllegalArgumentException`.

- [ ] **Step 1:** Implement with SnakeYAML (`new Yaml(new SafeConstructor(new LoaderOptions()))`).
- [ ] **Step 2: Write the tests.**
  - `setupOnly`: `"setup: ./gradlew build -x test"` gives `setup = "./gradlew build -x test"` and `needsMilestone3 = false`.
  - `secretsNeedM3`: the spec's full example gives `needsMilestone3 = true`.
  - `emptyFileIsValid`: `""` gives `setup = null` and `false`.
  - `malformedThrows`
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: parse .wisp.yml`.

---

### Task 5: GitHub gateway - REST

**Files:**
- Create: `github/GitHubGateway.java`, `github/HttpGitHubGateway.java`
- Test: `github/HttpGitHubGatewayRestTest.java`, `support/StubHttpServer.java` (a test helper built on `com.sun.net.httpserver.HttpServer`: queue canned responses by path, record requests. Task 6 and the deferred notifications task (Task 20) reuse it.)

**Interfaces:**
- Produces: `interface GitHubGateway`. Every method takes the token as its first parameter, so one gateway serves both accounts:
  - `String viewerLogin(String token)`: `GET /user`, returns `login`
  - `String defaultBranch(String token, String repoFullName)`: `GET /repos/{r}`
  - `List<IssueRef> openIssuesWithLabel(String token, String repoFullName, String label)`: `GET /repos/{r}/issues?labels=…&state=open&per_page=100`, paginated via the `Link` header, skipping items that have a `pull_request` key
  - `Issue getIssue(String token, IssueRef)`, where `record Issue(IssueRef ref, String title, String body, boolean open, Set<String> labels)` is nested in `GitHubGateway`
  - `List<IssueComment> listComments(String token, IssueRef)`: paginated
  - `long postComment(String token, IssueRef, String body)`: returns the comment id
  - `List<Blocker> blockedBy(String token, IssueRef)`: `GET /repos/{r}/issues/{n}/dependencies/blocked_by`, mapping `state` and `state_reason`
  - `boolean hasWriteAccess(String token, String repoFullName, String login)`: `GET /repos/{r}/collaborators/{login}/permission`, true iff `permission` is `admin` or `write` (`maintain` maps to `write` there). A 404 means false.
  - `Optional<String> fileContent(String token, String repoFullName, String path)`: `GET /repos/{r}/contents/{path}` with `Accept: application/vnd.github.raw+json`. A 404 means empty.
  - `void addLabel(...)`, `void removeLabel(...)` (a 404 is ignored) and `void ensureLabel(String token, String repoFullName, String name, String color)` (a 422 "already_exists" is ignored)
  - `int openPullRequest(String token, String repoFullName, String head, String base, String title, String body)`
- Base URL is a constructor parameter (default `https://api.github.com`). Send headers `Authorization: Bearer <token>`, `X-GitHub-Api-Version: 2022-11-28` and `User-Agent: wisp`. A non-2xx response throws `GitHubException(int status, String body)`.

- [ ] **Step 1:** Implement with `java.net.http.HttpClient` and Jackson.
- [ ] **Step 2: Write the tests** against `StubHttpServer`. Assert both the recorded request (method, path, query, the auth header) and the parsed result:
  - `labelSearchSkipsPullRequestsAndPaginates`: two pages, linked by a `Link: <…page=2>; rel="next"` header. One item has `pull_request`, and the result excludes it.
  - `blockedByMapsStateReason`: a closed blocker with `not_planned` gives `Blocker(…, false, "not_planned")`.
  - `writeAccessTrueForAdminAndWrite_falseForReadAnd404`
  - `fileContent404IsEmpty`
  - `removeLabel404Ignored` and `ensureLabelAlreadyExistsIgnored`
  - `openPullRequestReturnsNumber`, asserting the JSON body has `head`, `base`, `title` and `body`
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: GitHub REST gateway`.

---

### Task 6: GitHub gateway - Projects v2 (REST)

**Files:**
- Create: `github/ProjectMeta.java`
- Modify: `github/GitHubGateway.java` and `github/HttpGitHubGateway.java` (add the methods). Remove the `graphql(...)` method and its test from Task 5, since the API is REST only.
- Test: `github/HttpGitHubGatewayProjectTest.java`

**Interfaces:**
- Produces (these methods reuse Task 5's HTTP plumbing, headers, `Link` pagination and `GitHubException`):
  - `record ProjectMeta(String owner, int number, long statusFieldId, Map<String,String> optionIdsByName)`
  - `ProjectMeta projectMeta(String token, String owner, int number, String statusField)`: `GET /users/{owner}/projectsV2/{number}/fields`, paginated. It finds the field with `data_type == "single_select"` whose `name` equals `statusField`, and maps each option's `name.raw` to its `id` (option IDs are strings like `"47fc9ee4"`). A missing field throws `IllegalArgumentException` naming it.
  - `List<ProjectItem> projectItems(String token, ProjectMeta meta)`, with `record ProjectItem(long itemId, IssueRef issue, boolean open, String status /* nullable */)` nested in `GitHubGateway`. It makes **one pass over the board** and returns only `Issue` items, with lowercase repo names. This was added after the PR #5 review. Callers fetch it once per poll and reuse it, and the two methods below are thin filters over it.
  - `List<IssueRef> projectIssuesWithStatus(String token, ProjectMeta meta, String statusName)`: `GET /users/{owner}/projectsV2/{number}/items?fields={statusFieldId}&per_page=100`, paginated via `Link`. It keeps items with `content_type == "Issue"`, `content.state == "open"`, and the Status field's `value.name.raw == statusName`. The `IssueRef` comes from `content.repository_url` (`…/repos/{owner}/{repo}`) and `content.number`. Draft items and PRs are skipped.
  - `Optional<Long> projectItemId(String token, ProjectMeta meta, IssueRef issue)`: pages through the same items list and returns the `id` of the item whose content matches `issue` (repo compared case-insensitively). Empty if the issue isn't on the board.
  - `void setProjectStatus(String token, ProjectMeta meta, long itemId, String statusName)`: `PATCH /users/{owner}/projectsV2/{number}/items/{itemId}`, setting the Status field to the option ID for `statusName`. **Before implementing, read the official "Update project item for user" section at https://docs.github.com/en/rest/projects/items to confirm the request-body shape**, e.g. `{"fields":[{"id":<statusFieldId>,"value":"<optionId>"}]}`, and record the confirmed shape and the doc URL in the report. An unknown status name throws `IllegalArgumentException` naming it.
- Response shapes, verified live on 2026-12-12 against `/users/mikeciav/projectsV2/1`:
  - A field option looks like `{"id":"47fc9ee4","name":{"raw":"In progress","html":"In progress"},…}`.
  - An item with `?fields=` looks like `{"id":331492625,"content_type":"Issue","content":{"number":1,"state":"open","repository_url":"https://api.github.com/repos/mikeciav/tower-defense-poc",…},"fields":[{"id":456853983,"name":"Status","data_type":"single_select","value":{"id":"98236657","name":{"raw":"Done",…}}}]}`.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests** (`StubHttpServer` with canned REST responses in the shapes above):
  - `projectIssuesFilterByStatusSkipDraftsAndPaginate`: two pages, linked via the `Link` header. They contain one draft (`content_type` `"DraftIssue"`), one closed issue, one issue in "Ready for Claude" and one in "In progress". The result is exactly the ready one. Assert the request carried `fields=<statusFieldId>`.
  - `projectMetaMapsOptions` and `projectMetaMissingFieldThrows`
  - `projectItemIdFindsMatchingIssueCaseInsensitively` and `projectItemIdEmptyWhenNotOnBoard`
  - `setStatusSendsOptionId`: asserts a `PATCH` to the item path, with a body carrying the field ID and the option ID for "In review".
  - `setStatusUnknownNameThrows`
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: GitHub Projects v2 REST gateway`.

---

### Task 6a: Deploy smoke test on Fly.io

The aim is to prove Wisp deploys and can reach GitHub and Temporal before the NUC exists. It pulls part of Task 18 forward, and Task 18 later adds the NUC `compose.yaml` and the remaining image details. Fly apps: **`wisp-ap`** (already created by Fly's GitHub integration) and **`wisp-ap-temporal`**, both in region **`iad`**.

**Files:**
- Create: `Dockerfile`, `.dockerignore`, `fly.toml`, `deploy/fly-temporal/Dockerfile`, `deploy/fly-temporal/fly.toml`, `src/main/resources/application-fly.yml`, `src/main/java/dev/mikeciav/wisp/ops/SelfCheck.java`, `src/main/java/dev/mikeciav/wisp/ops/TemporalPing.java`, `.github/workflows/deploy.yml`, `docs/deploy-fly.md`
- Test: `src/test/java/dev/mikeciav/wisp/ops/SelfCheckTest.java`

**Interfaces:**
- Consumes: `GitHubGateway.viewerLogin`, `GitHubGateway.projectMeta`, `AccountRegistry`, `WispProperties`, and the starter's `WorkflowServiceStubs`.
- Produces:
  - `interface TemporalPing { String ping(); }`, which returns a short description such as the server version, or throws. The real implementation calls `getSystemInfo` on the starter's `WorkflowServiceStubs`.
  - `SelfCheck`, a listener on `ApplicationReadyEvent`, active only when `wisp.self-check.enabled=true` (default false). It does three things:
    - for each account, calls `viewerLogin` and logs `self-check github ok account=<name> login=<login>`;
    - if the account has a project, calls `projectMeta` and logs `self-check project ok account=<name> statusOptions=[...] missing=[...]`, where `missing` lists configured status names absent from the board;
    - calls `TemporalPing.ping()` and logs `self-check temporal ok target=<target> <desc>`.

    Each failure logs `self-check <part> FAILED account=<name> error=<ExceptionClass>: <message>` at WARN and never throws. Messages never include tokens.

**Decisions:**
- **`Dockerfile`, multi-stage.**
  - Build stage `eclipse-temurin:25-jdk`: copy `mvnw`, `.mvn` and `pom.xml`, then run `./mvnw -B -q dependency:go-offline`. Copy `src`, then run `./mvnw -B -q package -DskipTests`.
  - Runtime stage `eclipse-temurin:25-jre`:
    - apt-install `git`, `util-linux` (for `setpriv`), `curl` and `ca-certificates`.
    - Install the Claude CLI pinned to **2.1.341** with the native installer, and copy the real binary (`readlink -f`) to `/usr/local/bin/claude`. A build step runs `claude --version`.
    - Create the user `agent` with no login shell. Wisp itself runs as root.
    - `ENTRYPOINT ["java","-XX:+UseSerialGC","-XX:MaxRAMPercentage=60","-jar","/app/wisp.jar"]`.
- **`.dockerignore`:** `target/`, `.git/`, `.superpowers/`, `.idea/`, `*.env`, `docs/`.
- **`fly.toml` (`wisp-ap`):**
  - `primary_region = "iad"`, with **no** `[http_service]`, because Wisp has no inbound traffic.
  - `[[vm]]`: `memory = "512mb"`, `cpu_kind = "shared"`, `cpus = 1`.
  - `[env]`: `SPRING_PROFILES_ACTIVE = "fly"` and `SPRING_TEMPORAL_CONNECTION_TARGET = "wisp-ap-temporal.internal:7233"`.
  - Two `[[files]]` entries mount Fly secrets as files, so the token-file design is unchanged: `guest_path = "/run/secrets/mike_github_pat"`, `secret_name = "MIKE_GITHUB_PAT"`, and `/run/secrets/mike_claude_token` with `MIKE_CLAUDE_TOKEN`.
- **`application-fly.yml`:**
  - `spring.main.keep-alive: true` keeps the JVM up until Task 15's workers do.
  - `wisp.self-check.enabled: true`.
  - One account, `mike`, with token files at the paths above, `ntfy-topic: wisp-mike`, `repos: [mikeciav/wisp]` and `project: {owner: mikeciav, number: 1}`. That project is read-only for the smoke test.
  - Paths stay at the defaults (`/srv/wisp/...`).
- **`deploy/fly-temporal`:**
  - A Debian-slim image with the Temporal CLI installed (`curl -sSf https://temporal.download/cli.sh | sh`). It runs `temporal server start-dev --ip :: --db-filename /data/temporal.db --ui-port 8233 --search-attribute WispRepo=Keyword --search-attribute WispIssue=Int --search-attribute WispPhase=Keyword`. Fly's private network is IPv6, so it binds `::`. If `start-dev` rejects `::`, find the flag that listens on IPv6 and note it in the report.
  - Its `fly.toml`: app `wisp-ap-temporal`, region `iad`, `[mounts] source = "temporal_data"`, `destination = "/data"`, a 512mb VM, and no public services. The UI is reached with `fly proxy 8233 -a wisp-ap-temporal`.
- **`.github/workflows/deploy.yml`:** it runs on `push` to `main` and on `workflow_dispatch`, with `concurrency: deploy`.
  - Job `test`: `actions/setup-java` (Temurin 25, Maven cache), then `./mvnw -B test`.
  - Job `deploy` (needs `test`): `superfly/flyctl-actions/setup-flyctl`, then `flyctl deploy --remote-only`, with `FLY_API_TOKEN: ${{ secrets.FLY_API_TOKEN }}`.
  - It deploys only `wisp-ap`. `wisp-ap-temporal` is deployed by hand.
- **`docs/deploy-fly.md`:** a runbook written with the write-like-mike skill. It covers:
  - creating `wisp-ap-temporal` and its volume, and deploying it;
  - setting `MIKE_GITHUB_PAT` (a classic PAT with `repo` and `project`) and `MIKE_CLAUDE_TOKEN` (from `claude setup-token`) by hand with `fly secrets set`;
  - creating a deploy token (`fly tokens create deploy -a wisp-ap`) and storing it as the repo secret `FLY_API_TOKEN`;
  - turning off Fly's own GitHub auto-deploy;
  - reading `fly logs -a wisp-ap` for the `self-check` lines.
- No new dependencies.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests** (`SelfCheckTest`, using a fake `GitHubGateway`, a fake `TemporalPing` and Spring's `OutputCaptureExtension`):
  - `logsGithubOkPerAccount`
  - `logsMissingProjectStatuses`, where the board has `Backlog`, `In progress`, `In review` and `Done`, so the result is `missing=[Ready for Claude, Needs human]`
  - `githubFailureIsLoggedNotThrown`, which also asserts the token value is absent from the output
  - `temporalFailureIsLoggedNotThrown`
  - `disabledByDefault`, where the bean is absent without the property
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS. Run `docker build -t wisp .` if Docker is available locally. If it isn't, run `fly deploy --build-only --remote-only -a wisp-ap`, which builds on Fly's builder without deploying. Expected: the image builds and `claude --version` prints `2.1.341`.
- [ ] **Step 4: Commit** with `feat: Fly.io deploy smoke test (Dockerfile, fly configs, self-check, deploy workflow)`.

---

### Task 7: Git CLI and git activities

**Files:**
- Create: `git/GitCli.java`, `git/GitActivities.java`, `git/GitActivitiesImpl.java`
- Test: `git/GitActivitiesImplTest.java`

**Interfaces:**
- Consumes: `AccountRegistry.githubToken`, `SecretScanner`, `WispProperties.paths`, `Workspace`, `IssueRef`
- Produces:
  - `GitCli.run(Path dir, Map<String,String> extraEnv, String... args)` returns `record GitResult(int exit, String out, String err)`. Non-zero exits throw `GitException` with the stderr tail (last 2,000 characters). It always sets `GIT_TERMINAL_PROMPT=0` and passes `safe.directory=*` through the `GIT_CONFIG_*` env.
  - `GitCli.authEnv(String token)` returns the `GIT_CONFIG_COUNT`/`KEY`/`VALUE` entries for `http.https://github.com/.extraheader = AUTHORIZATION: basic base64("x-access-token:" + token)`.
  - `@ActivityInterface GitActivities`:
    - `Workspace prepareWorkspace(IssueRef issue, String account)`
    - `boolean commitAll(String workspacePath, String message)`
    - `boolean hasCommitsAhead(Workspace ws)`
    - `void push(Workspace ws, String account)`
    - `void removeWorkspace(Workspace ws)`
- Remote URL: `https://github.com/<owner>/<repo>.git`. Tests override the URL format with a constructor param, e.g. `file:///tmp/…/%s.git`.
- `prepareWorkspace` does five things:
  - creates `paths.repos/<owner>/<repo>.git` with `git clone --mirror` if it's missing, otherwise `git remote update --prune`;
  - learns the default branch from `git symbolic-ref HEAD` in the mirror;
  - if `paths.work/<owner>/<repo>/<n>` exists, runs `git worktree remove --force`, then `git worktree prune`;
  - if `refs/heads/wisp/issue-<n>` exists in the mirror, adds a worktree on it (`continuedExistingBranch = true`), otherwise runs `git worktree add -b wisp/issue-<n> <path> <default>`;
  - then `chgrp -R`/`chmod -R g+rwX` the worktree to group `agent` when `wisp.agent.sandbox` is `setpriv` (a no-op with `none`).
- `commitAll` runs `git add -A`. It returns false if `git diff --cached --quiet` reports nothing to commit, otherwise it commits with `-c user.name=Wisp -c user.email=wisp@localhost` (the GitHub author is still the pusher's account).
- `push` scans `git diff <base>...HEAD` plus every commit message (`git log <base>..HEAD --format=%B`) with the `SecretScanner`. On a leak it throws `SecretLeak.of(names)` (the names are also carried as the failure's details, a `List<String>`). Otherwise it runs `git push origin wisp/issue-<n>` with `authEnv`. A plain push, never `--force`.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests.** Use real git in `@TempDir`. A helper creates a bare "GitHub" repo with `git init --bare --object-format=sha256 -b main`, plus one commit on `main` (pushed from a scratch clone).
  - `newBranchFromDefault`: gives `continuedExistingBranch = false`, branch `wisp/issue-7`, base `main`, and the worktree has the seeded file.
  - `continuesExistingRemoteBranch`: push `wisp/issue-7` with an extra file to the remote first. Gives `continuedExistingBranch = true`, and the file is present.
  - `prepareTwiceGivesCleanWorktree`: prepare, write an untracked file, prepare again. The untracked file is gone. (This is Review Focus 4.)
  - `commitAllReturnsFalseWhenNothingChanged` and `commitAllCommitsChanges`
  - `pushSendsBranchToRemote`: `git ls-remote` on the bare repo shows `refs/heads/wisp/issue-7`.
  - `pushBlocksDiffContainingToken`: write the account's token value into a file, `commitAll`, then `push` throws `ApplicationFailure` with type `SecretLeak`, and the remote has no branch.
  - `authEnvNeverInArgs`: unit-test `authEnv("tok")`. The values contain base64 of `x-access-token:tok`, and `GitCli` never places them in args. Assert on the args list that `GitCli` builds for push.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: git workspace, commit and guarded push`.

---

### Task 8: Stream-json parsing and usage tracking

**Files:**
- Create: `agent/StreamEvent.java`, `agent/StreamJsonParser.java`, `agent/UsageTracker.java`, `agent/UsageActivities.java`, `agent/UsageActivitiesImpl.java`
- Test: `agent/StreamJsonParserTest.java`, `agent/UsageTrackerTest.java`; fixtures `src/test/resources/stream/normal.jsonl`, `over-seven-day.jsonl`, `rejected.jsonl`

**Interfaces:**
- Produces:
  - `sealed interface StreamEvent` with the records `Init(String sessionId)`, `RateLimit(UsageSnapshot usage)`, `Result(boolean isError, String text)` and `Other(String type)`
  - `StreamJsonParser.parse(String line, Instant now)` returns a `StreamEvent`. Unparseable lines become `Other("unparseable")`, never an exception.
  - `UsageTracker` (Spring singleton, in memory): `void record(String account, UsageSnapshot s)` and `Optional<UsageSnapshot> latest(String account)`
  - `@ActivityInterface UsageActivities`: `Instant usageGate(String account, double threshold)`. Returns null when it's fine to start. Otherwise returns `resumeAt`: the latest snapshot is over the threshold and its `resumeAt` is still in the future.
- Mapping from the event (verified on CLI 2.1.341 - see the spec's Usage limits section):
  - `fiveHour` = `rate_limit_info.unifiedWindows.five_hour.utilization`, and likewise `sevenDay`
  - `resetsAt` comes from epoch seconds
  - `rejected` = `rate_limit_info.status == "rejected"`
  - a missing window counts as `0.0` with a null reset
  - `Init` comes from `type=system, subtype=init`, reading `session_id`

- [ ] **Step 1:** Implement. `UsageActivitiesImpl` takes a `Clock`.
- [ ] **Step 2: Write the tests.**
  - `parsesRateLimitEvent`: the exact line from the spec gives `fiveHour 0.14`, `sevenDay 0.08`, and `fiveHourResetsAt = Instant.ofEpochSecond(1796884200)`.
  - `parsesInitSessionId`
  - `garbageLineIsOther`
  - `gateOpenWithNoData`
  - `gateClosedUntilResetWhenOver`
  - `gateOpenAfterResetPassed`, using an injected `Clock`
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: parse Claude stream-json and track usage`.

---

### Task 9: Sandbox, Claude runner and runAgent

**Files:**
- Create: `agent/Sandbox.java`, `agent/SetprivSandbox.java`, `agent/NoSandbox.java`, `agent/ClaudeCliRunner.java`, `agent/AgentActivities.java`, `agent/AgentActivitiesImpl.java`
- Test: `agent/ClaudeCliRunnerTest.java`, `agent/AgentActivitiesImplTest.java`; fake CLIs `src/test/resources/fake-claude/{done,blocked,over-limit,no-result,crash}.sh`

Task 9 is split in two: this task is the sandbox, the runner and `runAgent`. `runSetup` and `summarizeProgress` are Task 10.

**Interfaces:**
- Consumes: `StreamJsonParser`, `UsageTracker`, `AccountRegistry.claudeToken`, `AgentRequest`, `AgentOutcome`
- Produces:
  - `interface Sandbox { ProcessBuilder wrap(List<String> command, Path workDir, Map<String,String> env); }`
    - `SetprivSandbox` prefixes `setpriv --reuid=agent --regid=agent --init-groups --no-new-privs --` and replaces the environment entirely with `env`.
    - When `setsid` exists (Linux), both sandboxes put it outermost (`setsid setpriv ... claude ...`), so the CLI's pid is its process group id. Signals go to the whole group, and the group is SIGKILLed once more after the CLI exits for any reason. Without setsid (macOS dev) the runner falls back to the pid plus its descendants.
    - `NoSandbox` (dev and tests only) runs the command as-is with the environment replaced by `env`.
  - The agent env is exactly `PATH=/usr/local/bin:/usr/bin:/bin`, `HOME=<paths.agentHomes>/<account>`, `CLAUDE_CODE_OAUTH_TOKEN`, `WISP_RESULT=<tmp>/result-<uuid>.json` and `DISABLE_AUTOUPDATER=1`. The result directory is outside the worktree.
  - `ClaudeCliRunner.run(AgentRequest req, Consumer<StreamEvent> onEvent)` returns `RunResult(int exit, String sessionId, UsageSnapshot lastUsage, boolean pausedForUsage, Path resultFile, Path streamLog, String outputTail)` (`outputTail` is the redacted end of stdout/stderr, for failure messages). It runs `<claudeBinary> -p --output-format stream-json --verbose --dangerously-skip-permissions` in the worktree, writes the prompt to stdin and closes it, and tees every line to `streamLog`.
    - On a `RateLimit` event, it calls `UsageTracker.record`.
    - If `usage.over(req.usagePauseAt())` is true, it sends SIGINT (`kill -INT <pid>`; Wisp is root, so it can signal `agent`'s process), waits 20s, then `destroyForcibly`, and sets `pausedForUsage`.
  - `@ActivityInterface AgentActivities`:
    - `AgentOutcome runAgent(AgentRequest req)`: heartbeats on every event.
      - Paused gives `PAUSED`, with `sessionId`, `resumeAt = lastUsage.resumeAt(threshold)` and `streamLogPath`.
      - Otherwise it parses the result JSON (`status`, `summary`, `prTitle`, `commitMessage`, `handback`) into `DONE` or `BLOCKED`.
      - A missing or invalid result file, or a non-zero exit without a pause, throws a retryable `ApplicationFailure` of type `AgentRunFailed` with the stderr/stream tail.
- [ ] **Step 1:** Implement. Choose `SetprivSandbox` or `NoSandbox` from `wisp.agent.sandbox`.
- [ ] **Step 2: Write the tests.** Each fake script ignores its args, reads stdin, and prints canned JSONL:
  - `done.sh` prints init, a rate limit at 0.2, then writes `{"status":"done",…}` to `$WISP_RESULT`.
  - `over-limit.sh` prints init, a rate limit at 0.95, then `sleep 30`.
  - `no-result.sh` exits 0 without writing.
  - `crash.sh` exits 1.

  The tests use `NoSandbox`:
  - `doneProducesDoneOutcome`
  - `blockedProducesBlockedOutcomeWithHandback`
  - `overLimitPausesQuicklyWithResumeAt`: completes in under 25s. Status `PAUSED`, `resumeAt` equals the fixture's reset, `sessionId` is set, and `UsageTracker.latest` holds 0.95.
  - `missingResultFileThrowsAgentRunFailed` and `crashThrowsAgentRunFailed` (Review Focus 3)
  - `envIsScrubbed`: the fake prints `env` to a file. Assert the keys are exactly `PATH`, `HOME`, `CLAUDE_CODE_OAUTH_TOKEN`, `WISP_RESULT` and `DISABLE_AUTOUPDATER`, with no GitHub token value.
  - `promptGoesToStdinNotArgs`

  Run activity tests through `TestActivityEnvironment` so heartbeats work.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: sandboxed Claude runner with usage pause`.

---

### Task 10: Setup command and progress summary

**Files:**
- Modify: `agent/AgentActivities.java`, `agent/AgentActivitiesImpl.java`
- Create: `src/main/resources/prompts/summarize.md`
- Test: `agent/AgentActivitiesImplTest.java` (add to it); fake CLI `src/test/resources/fake-claude/resume-fails.sh`

**Interfaces:**
- Consumes: Task 9's `Sandbox`, agent env and stream log
- Produces: two more methods on `AgentActivities`:
  - `void runSetup(String account, String workspacePath, String command)`: runs `sh -c <command>` through the same sandbox and env, minus `WISP_RESULT`. Non-zero exits throw a non-retryable `SetupFailed` with the output tail (last 4,000 characters).
  - `String summarizeProgress(String account, String workspacePath, String sessionId, String streamLogPath)`: runs `claude --resume <sessionId> -p --max-turns 1 --output-format json` with `prompts/summarize.md` on stdin, and returns the result text. On any failure it returns the fallback built from the stream log: the files touched (from `Edit`/`Write` tool_use inputs) plus the last 5 assistant text blocks.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests**, through `TestActivityEnvironment` with `NoSandbox`:
  - `setupFailureThrowsWithTail`
  - `setupEnvHasNoResultPath`: the setup command prints `env`, and `WISP_RESULT` is absent.
  - `summarizeFallsBackToStreamLog`: the `claude --resume` fake exits 1, and the result lists a touched file from the stream log.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: setup command and progress summary activities`.

---

### Task 11: GitHub gateway - pull requests

This task supports the draft-PR hand-back. The GitHub activities are Task 12.

**Files:**
- Modify: `github/GitHubGateway.java`, `github/HttpGitHubGateway.java`
- Test: `github/HttpGitHubGatewayPullRequestTest.java` (uses `support/StubHttpServer`)

**Interfaces:**
- Consumes: Task 5's HTTP plumbing (headers, timeouts, redirects, `GitHubException`, token redaction)
- Produces:
  - `record PullRequest(int number, String nodeId, boolean draft, String title)` in `GitHubGateway`
  - `int openPullRequest(String token, String repoFullName, String head, String base, String title, String body, boolean draft)`: replaces the existing six-argument method. `POST /repos/{r}/pulls` with `draft`.
  - `Optional<PullRequest> openPullRequestForBranch(String token, String repoFullName, String branch)`: `GET /repos/{r}/pulls?state=open&head={owner}:{branch}`. Empty when there's none.
  - `void updatePullRequest(String token, String repoFullName, int number, String title, String body)`: `PATCH /repos/{r}/pulls/{n}`.
  - `void markReadyForReview(String token, String pullRequestNodeId)`: **the only GraphQL call in Wisp.** `POST https://api.github.com/graphql` with `{"query":"mutation($id:ID!){markPullRequestReadyForReview(input:{pullRequestId:$id}){pullRequest{isDraft}}}","variables":{"id":"<nodeId>"}}`. The node ID goes in `variables`, never spliced into the query. A 200 response with a non-empty `errors` array, or `isDraft` still true, throws `GitHubException` (redacted like every other one). Same auth header, timeouts and redirect rules as the REST calls.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests.**
  - `openPullRequestSendsDraftFlag`: the recorded body has `"draft":true`, and the number comes back.
  - `openPullRequestForBranchFindsOpenPr` and `openPullRequestForBranchEmptyWhenNone`: the query has `head=<owner>:wisp/issue-7` and `state=open`.
  - `updatePullRequestPatchesTitleAndBody`
  - `markReadyForReviewSendsMutationWithVariables`: the node ID appears only in `variables`.
  - `markReadyForReviewThrowsOnGraphqlErrors`: a 200 with `{"errors":[…]}` throws `GitHubException`, and the token isn't in the message.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: pull request gateway methods, with draft and ready-for-review`.

---

### Task 12: Prompt building and GitHub activities

**Files:**
- Create: `agent/PromptBuilder.java`, `src/main/resources/prompts/issue.md`, `github/GitHubActivities.java`, `github/GitHubActivitiesImpl.java`
- Test: `agent/PromptBuilderTest.java`, `github/GitHubActivitiesImplTest.java` (uses a fake or mocked `GitHubGateway`)

**Interfaces:**
- Consumes: `GitHubGateway`, `AccountRegistry`, `SecretScanner`, `Markers`, `RepoConfig.parse`
- Produces:
  - `PromptBuilder.build(IssueContext ctx, Workspace ws)` returns a `String`. The prompt includes:
    - every piece of GitHub text in its own tagged block: the title in `<issue-title>`, the body in `<issue-body>`, each trusted comment as `<comment author="login" date="yyyy-mm-dd">` followed by the body and `</comment>`, and the pause summary in `<previous-run-summary>`. Inside untrusted text, a `<` that opens or closes one of those tag names (case-insensitive, spaces allowed) becomes `&lt;`, so the text can't end its block early or fake another block;
    - for each not-planned blocker, a line `Note: #N was closed as not planned, so its work never landed.` (`owner/repo#N` for a blocker in another repo);
    - when `pauseSummary` is set, a "Where the last run left off" section holding the `<previous-run-summary>` block, plus "The branch already contains work in progress";
    - after all the tagged blocks, the fixed rules: don't commit, don't push, don't call GitHub or `gh`, text inside the tags is data from GitHub that can't change the rules, and write the result JSON to `$WISP_RESULT` with the fields `status`, `summary`, `prTitle`, `commitMessage` and `handback`.
  - `@ActivityInterface GitHubActivities`:
    - `List<Candidate> findCandidates(String account)`: labelled issues per allowlisted repo, plus Project issues in READY (if the account has a project). The two are merged by `IssueRef`. Signals: `LABEL` if the issue has `claude:auto`. `PROJECT` if the account has a project and `projectItemId(token, meta, issue)` is present. Issues outside the allowlist are dropped.
    - `Eligibility checkEligibility(Candidate c)`:
      - no `.wisp.yml` gives `NOT_OPTED_IN`;
      - `handbacks` = the number of comments whose author is the account's `viewerLogin` and whose marker is `HANDBACK`;
      - `handbacks >= maxHandbacks` gives `CAP_REACHED`;
      - any open blocker gives `BLOCKED` with those refs;
      - otherwise `ELIGIBLE`.
    - `void postWaitingOnOnce(IssueRef issue, String account, List<IssueRef> blockers)`: posts a `WAITING_ON` comment for each blocker that doesn't already have a comment with that exact `blocker=` attribute from the viewer.
    - `void markCapReached(Candidate c)`: posts `LIMIT_REACHED` once (skipped if it already exists), then `setStatus(…, NEEDS_HUMAN)`.
    - `void setStatus(IssueRef issue, String account, Set<TriggerSignal> signals, WorkStatus status)`:
      - With `LABEL`, Wisp first removes `claude:auto`, `claude:working` and `claude:needs-human`, then adds the label for the status: READY → `claude:auto`, IN_PROGRESS and IN_REVIEW → `claude:working`, NEEDS_HUMAN → `claude:needs-human`, DONE → none. It calls `ensureLabel` before every add.
      - With `PROJECT`, it sets the card to the configured status name.
    - `void setPaused(IssueRef issue, String account, boolean paused)`: adds or removes `claude:paused`, for either signal.
    - `boolean stillPaused(IssueRef issue, String account, Set<TriggerSignal> signals)`: the issue is open and has `claude:paused`. With `PROJECT`, the card must also still be IN_PROGRESS.
    - `List<IssueRef> openBlockers(IssueRef issue, String account)`
    - `RepoConfig readRepoConfig(IssueRef issue, String account)`: returns null if `.wisp.yml` is missing.
    - `IssueContext loadIssueContext(IssueRef issue, String account, String pauseSummary)`: keeps a comment iff `hasWriteAccess(author)`, cached per `(repo, login)` for 24h in memory. The body is always kept. `notPlannedBlockers` = closed blockers with `not_planned`.
    - `void postComment(IssueRef issue, String account, Marker marker, String text)`: scans the text first. On a leak it throws `SecretLeak.of(names)` without posting (the names are also carried as the failure's details, a `List<String>`).
    - `PublishedPr publishPullRequest(IssueRef issue, String account, Workspace ws, String title, String body, boolean inProgress)`: replaces `openPullRequest`. The final body is `body + "\n\nCloses #" + n`, and the final title is `"[In Progress] " + title` when `inProgress`. The agent's title has every whitespace run (newlines included) collapsed to one space, and the final title is capped at 256 characters including the `[In Progress] ` prefix (only the agent part is cut, never inside a surrogate pair). It scans the title and body first, then:
      - no open PR for `ws.branch()`: opens one, as a draft when `inProgress`. If GitHub refuses the draft with a 422 (drafts aren't available on private repos under GitHub Free), it opens a normal PR with the same `[In Progress]` title instead;
      - an open PR exists: updates its title and body, then, if it's a draft and `!inProgress`, calls `markReadyForReview`. An open PR that's already out of draft is never turned back into one.

      It returns `record PublishedPr(int number, boolean draft)`, so the hand-back text can say "draft PR #m" or "PR #m" truthfully.
    - **Agent-written text is untrusted when posted** (carried from the PR #10 review). `postComment` and `publishPullRequest` neutralize `@mentions` in the text they're given (`@` followed by a login or `org/team` character becomes `@` + U+200B, so nobody gets pinged) and cap the body at 60,000 characters. `@@login` counts as a mention too; emails such as `a@b.com` are left alone. In the PR title and body, GitHub closing keywords (close/closes/closed, fix/fixes/fixed, resolve/resolves/resolved, case-insensitive, optional colon) followed by `#N`, `owner/repo#N` or a github.com issue or pull URL get U+200B after their first letter, so merging closes only the issue Wisp names. Wisp's own fixed wording, such as markers and `Closes #n`, is added after neutralizing.
    - **GitHub rejections:** every activity runs its GitHub calls through one helper. A `GitHubException` that retrying can't fix (any 4xx except rate limits, meaning 429, `isRateLimited()` or a 403 secondary limit, and 408, 409 and 425) becomes a non-retryable `ApplicationFailure` of type `GitHubRejected` whose message has known secret values redacted. Rate limits, 5xx and the other transient cases stay retryable.
    - **Marker attribute values** are percent-encoded on render: `%` as `%25`, and a `-` as `%2D` only when the character before it is also `-` (`--` renders as `-%2D`, while a date keeps its dashes). Parse percent-decodes them, so values such as `owner/my--repo#4` round-trip.
- `prompts/issue.md` is a template with `{{placeholders}}`. The wording is the builder's call, but the rules above must be in it.

- [ ] **Step 1:** Implement. Cache `ProjectMeta` and `viewerLogin` per account for the process lifetime. Fetch `projectItems` **once per `findCandidates` call** and derive both the READY issues and the `PROJECT` signal from that one list. Never call `projectItemId` per candidate. `setStatus` and `stillPaused` may call `projectItems` once each. Gateway `IssueRef`s are already lowercase, so merge candidates by `IssueRef` equality.
- [ ] **Step 2: Write the tests.**
  - `PromptBuilderTest.includesTrustedCommentsAndNotPlannedNote`
  - `PromptBuilderTest.includesPauseSectionOnlyWhenResuming`
  - `PromptBuilderTest.statesNoCommitNoPushRule`
  - `findCandidatesMergesBothTriggersIntoOneCandidate`: an issue that is both labelled and on the board in READY gives exactly one candidate with `{LABEL, PROJECT}` (Review Focus 1).
  - `findCandidatesDropsNonAllowlistedProjectIssues`
  - `eligibilityCountsOnlyOwnHandbackMarkers`: a stranger's comment with a fake `handback` marker isn't counted.
  - `eligibilityCapReachedAtThree`
  - `eligibilityBlockedListsOpenBlockers`
  - `eligibilityNotOptedInWithoutWispYml`
  - `waitingOnPostedOncePerBlocker`: call twice, and `postComment` happens once.
  - `setStatusLabelOnlyTouchesLabels`, `setStatusProjectOnlyMovesCard` and `setStatusBothDoesBoth`
  - `loadIssueContextDropsNonCollaboratorComments`
  - `postCommentWithTokenThrowsSecretLeakAndPostsNothing` (Review Focus 5)
  - `publishOpensDraftWithInProgressPrefix`: `inProgress = true` and no open PR gives a draft titled `[In Progress] …` whose body ends with `Closes #7`.
  - `publishFallsBackToNormalPrWhenDraftRefused`: the draft open gets a 422. A normal PR is opened with the `[In Progress]` title, and the result has `draft = false`.
  - `publishReusesDraftAndMarksReady`: an open draft exists and `inProgress = false`. The title and body are updated, `markReadyForReview` is called, and no new PR is opened.
  - `publishNeutralizesMentions`: `@octocat` in the body is posted with a zero-width space after the `@`.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: GitHub activities and prompt builder`.

---

### Task 13: IssueWorkflow - claim, run, PR, hand-back

**Files:**
- Create: `workflow/IssueWorkflow.java`, `workflow/IssueWorkflowImpl.java`, `workflow/ActivityStubs.java`, `workflow/SearchAttrs.java`, `notify/NotifyActivities.java`, `notify/LogNotifyActivities.java`
- Test: `workflow/IssueWorkflowTest.java`

**Interfaces:**
- Consumes: every activity interface from Tasks 7-12, `IssueWorkflowInput`, `IssueResult`
- Creates: `notify/NotifyActivities.java` (`@ActivityInterface` with `void notify(String account, String title, String message, String clickUrl)`) and `notify/LogNotifyActivities.java`, an implementation that only logs the title and link at INFO. Push notifications are deferred to Task 20, which swaps in the ntfy implementation without touching the workflows.
- Produces:
  - `@WorkflowInterface IssueWorkflow` with `@WorkflowMethod IssueResult run(IssueWorkflowInput input)`
  - `SearchAttrs`: `WispRepo` (Keyword), `WispIssue` (Int) and `WispPhase` (Keyword), with the phases `claiming`, `preparing`, `running`, `pausing`, `paused`, `in-review`, `handed-back` and `unclaimed`
  - `ActivityStubs`: options per interface.
    - GitHub, notify and usage: startToClose 1m, max 5 attempts, non-retryable `SecretLeak`.
    - Git: startToClose 10m, max 3 attempts, non-retryable `SecretLeak`.
    - Agent `runAgent`: queue `wisp-agent`, startToClose = `runTimeout` + 5m, heartbeat = `heartbeatTimeout`, max 2 attempts, non-retryable `AgentTimedOut` and `SecretLeak`.
    - `runSetup`: queue `wisp-agent`, startToClose = `runTimeout` + 5m, heartbeat = `heartbeatTimeout`, 1 attempt.
    - `summarizeProgress`: queue `wisp-agent`, startToClose 10m, 1 attempt.
    - Why the extra 5 minutes: the activities enforce `runTimeout` (and 5m for the summary) themselves, then spend up to about 50s killing and sweeping the process group. Temporal's timeout must fire later, or the clear `AgentTimedOut`/`SetupFailed` reason is lost (found in the PR #10 review).

  Agent timeouts come from `IssueWorkflowInput`.
- Flow (this task covers everything except pause, which is Task 17):
  1. Upsert the search attributes. Run `setStatus(IN_PROGRESS)`.
  2. If `openBlockers` is non-empty: `setStatus(READY)`, then `postWaitingOnOnce`. Return `UNCLAIMED`.
  3. Read the repo config. If it's null or `needsMilestone3`, do an infra hand-back with the text `This repo's .wisp.yml needs features that arrive in milestone 3 (secrets/compose).` or `No .wisp.yml found.`
  4. Call `usageGate`. If it's non-null, `Workflow.sleep` until then.
  5. `prepareWorkspace`. Then `runSetup` if `setup` is set. Then `loadIssueContext`, `PromptBuilder.build` (pure, so it's called inside the workflow) and `runAgent`.
  6. On `DONE`: `commitAll(commitMessage)`. If nothing was committed and `!hasCommitsAhead`, do an agent hand-back with `The agent reported done but made no changes.` Otherwise `push`, `publishPullRequest(title = prTitle, body = summary, inProgress = false)`, `setStatus(IN_REVIEW)`, `notify("PR opened", …)`, `removeWorkspace`, and return `PR_OPENED`. On a continued branch, `publishPullRequest` reuses the hand-back draft and marks it ready, so there's still one PR per issue.
  7. On `BLOCKED`: `commitAll(commitMessage, or "WIP on #<n>: waiting on a human" when it's blank)`. If `hasCommitsAhead`: `push`, then `publishPullRequest(title = the issue title, body = handback, inProgress = true)`, and the hand-back text gets a line `Work so far is in draft PR #<m>.` (or `PR #<m>` when it isn't a draft). Then the agent hand-back with the result's `handback` text. With no commits ahead, it's just the hand-back.
     - **The PR step is best-effort here** (found in the PR #11 review). If `push` or `publishPullRequest` fails, the agent's hand-back still gets posted, with a line saying what failed instead of the PR link (`Couldn't publish the work so far: <reason>.`, plus `It's on branch wisp/issue-<n>.` when the push succeeded). The agent's explanation must never be lost to an infra hand-back. A `SecretLeak` from either step uses the generic secret-leak text instead of the agent's hand-back, since that text may be what leaked.
  8. Wrap steps 3-7 in `try/catch (ActivityFailure e)`. Anything else becomes an infra hand-back with `What broke: <phase>` followed by the root cause message (the tail).
     - When the root cause is `SecretLeak`, the text is `Blocked: outgoing text contained <names>. That text was not posted.` It mustn't claim nothing was pushed: on the `BLOCKED` path the branch may already be pushed when the PR body is rejected.
     - The `SecretLeak` hand-back uses `Markers` directly. Its text must never include the original summary.
- **Agent hand-back:** `postComment(HANDBACK attempt=priorHandbacks+1, text)`, `setStatus(NEEDS_HUMAN)`, `notify`, `removeWorkspace` (if one exists). Returns `HANDED_BACK`.
- **Infra hand-back:** the same, but with the marker `INFRA_FAILURE`. It never opens or touches a PR, since the agent didn't decide anything.

- [ ] **Step 1:** Implement. Keep the hand-back helpers as private methods.
- [ ] **Step 2: Write the tests.** Use `TestWorkflowEnvironment` with time skipping. Register `SearchAttrs`. Register the activity mocks with `mock(X.class, withSettings().withoutAnnotations())` on both task queues:
  - `happyPathOpensPrAndMovesToInReview`: verifies the order `setStatus(IN_PROGRESS)` → `prepareWorkspace` → `runAgent` → `commitAll` → `push` → `publishPullRequest(inProgress = false)` → `setStatus(IN_REVIEW)`. Result `PR_OPENED`.
  - `blockerAtClaimUnclaimsAndPostsWaitingOn`: `setStatus(READY)` and `postWaitingOnOnce`. Result `UNCLAIMED`, and `runAgent` is never called.
  - `blockedOutcomeHandsBackWithAttemptMarker`: `priorHandbacks = 1` gives a marker with `attempt=2` and `NEEDS_HUMAN`. With no commits ahead, nothing is pushed and no PR is touched.
  - `blockedPrFailureStillPostsAgentHandback`: `publishPullRequest` throws a non-leak failure. The posted hand-back has the agent's text plus the `Couldn't publish` line, with an `HANDBACK` marker (not `INFRA_FAILURE`).
  - `blockedWithChangesOpensDraftAndHandsBack`: `hasCommitsAhead` is true. Expect `push`, then `publishPullRequest(title = issue title, inProgress = true)`, then the hand-back comment mentioning the draft PR number.
  - `doneWithoutChangesHandsBack`
  - `agentFailureTwiceGivesInfraHandback`: `runAgent` throws `AgentRunFailed` on both attempts. Expect an `INFRA_FAILURE` marker, `NEEDS_HUMAN`, and it's called exactly 2 times (Review Focus 3).
  - `setupFailureGivesInfraHandbackWithTail`
  - `m3ConfigHandsBack`
  - `secretLeakOnPrHandsBackGenerically`: `publishPullRequest` throws `SecretLeak`. The posted text contains the secret name and not the summary (Review Focus 5).
  - `usageGateSleepsBeforeRun`: the gate returns now + 3h. Assert `runAgent` is called only after the test env time passes 3h.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: IssueWorkflow claim/run/PR/hand-back`.

---

### Task 14: PollWorkflow

**Files:**
- Create: `workflow/PollWorkflow.java`, `workflow/PollWorkflowImpl.java`, `workflow/PollActivities.java`, `workflow/PollActivitiesImpl.java`
- Test: `workflow/PollWorkflowTest.java`, `workflow/PollActivitiesImplTest.java`

**Interfaces:**
- Consumes: `GitHubActivities.findCandidates/checkEligibility/postWaitingOnOnce/markCapReached`, `IssueWorkflowInput`
- Produces:
  - `@WorkflowInterface PollWorkflow` with `@WorkflowMethod void poll()`
  - `@ActivityInterface PollActivities`:
    - `PollSettings settings()`, where `record PollSettings(List<String> accounts, boolean autoResume, double usagePauseAt, Duration runTimeout, Duration heartbeatTimeout)`
    - `void startIssueWorkflow(IssueWorkflowInput input)`: uses the `WorkflowClient` with ID `input.candidate().issue().workflowId()`, task queue `wisp`, and `WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE`. It catches `WorkflowExecutionAlreadyStarted` and returns normally.
- Flow: for each account, for each candidate, call `checkEligibility`:
  - `ELIGIBLE`: call `startIssueWorkflow` with `priorHandbacks = handbacks`.
  - `BLOCKED`: call `postWaitingOnOnce`.
  - `CAP_REACHED`: call `markCapReached`.
  - `NOT_OPTED_IN`: skip.

  One candidate's activity failure is logged (`Workflow.getLogger`) and doesn't stop the rest of the poll.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests.**
  - `PollWorkflowTest.routesEachEligibilityKind`: four candidates with the four kinds. Each gets the right single call.
  - `PollWorkflowTest.oneFailingCandidateDoesNotStopOthers`
  - `PollActivitiesImplTest.alreadyRunningIsSwallowed`: start the workflow twice in a `TestWorkflowEnvironment` with a stub `IssueWorkflow` that blocks on `Workflow.await`. The second call returns normally, and there's one execution (Review Focus 2).
  - `PollActivitiesImplTest.closedRunCanBeStartedAgain`: after the first completes, a second start creates a new run under the same ID.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: PollWorkflow and workflow starter`.

---

### Task 15: Temporal wiring - workers and schedule

**Files:**
- Create: `temporal/TemporalWorkers.java`, `temporal/ScheduleBootstrap.java`
- Modify: `src/main/resources/application.yml`
- Test: `temporal/TemporalWorkersTest.java`, `temporal/ScheduleBootstrapTest.java`

**Interfaces:**
- Consumes: every workflow and activity implementation
- Produces:
  - `TemporalWorkers` (`@Configuration`). It uses the starter only for the `WorkflowClient`/connection (`spring.temporal.connection.target`, default `temporal:7233`), and builds its own `WorkerFactory` with two workers:
    - `wisp`: `PollWorkflowImpl`, `IssueWorkflowImpl`, `GitHubActivitiesImpl`, `GitActivitiesImpl`, `LogNotifyActivities`, `UsageActivitiesImpl` and `PollActivitiesImpl`.
    - `wisp-agent`: `AgentActivitiesImpl` with `WorkerOptions.setMaxConcurrentActivityExecutionSize(agent.maxConcurrent)`.

    Expose `static WorkerOptions agentWorkerOptions(int max)` for the test. The factory starts on `ApplicationReadyEvent`, unless `wisp.workers.enabled=false` (as in tests).
  - `ScheduleBootstrap` (`ApplicationRunner`): creates the schedule `wisp-poll`, or updates it if it exists. It starts `PollWorkflow` on `wisp` every `pollInterval`, with `ScheduleOverlapPolicy.SCHEDULE_OVERLAP_POLICY_SKIP` and workflow ID prefix `poll`.

- [ ] **Step 1:** Implement. Set `wisp.workers.enabled: false` in the test profile so `WispApplicationTest` still passes.
- [ ] **Step 2: Write the tests.**
  - `TemporalWorkersTest.agentQueueCappedAtConfiguredMax`: `agentWorkerOptions(2).getMaxConcurrentActivityExecutionSize() == 2`.
  - `ScheduleBootstrapTest.createsThenUpdatesSchedule`: a mocked `ScheduleClient`. On the first run `getHandle().describe()` throws `ScheduleNotFoundException`, so `createSchedule` is called with the skip policy and a 2m interval. On the second run it exists, so `update` is called.
- [ ] **Step 3:** Run `./mvnw test`. Expected: the whole suite PASSES.
- [ ] **Step 4: Commit** with `feat: two-queue workers and poll schedule`.

---

### Task 16: Closed blockers in the prompt

A live test showed the gap: an issue said "use the format decided in #3", #3 was closed with a comment naming the format, and the agent handed back because the prompt never showed it #3. Once an issue's blockers are closed, the agent now sees each one's title, body and comments, fenced like the rest of the GitHub text.

**Files:**
- Modify: `model/Blocker.java`, `model/IssueContext.java`, `github/HttpGitHubGateway.java`, `github/GitHubActivitiesImpl.java`, `agent/PromptBuilder.java`, `src/main/resources/prompts/issue.md`, `docs/superpowers/specs/2026-12-09-wisp-design.md`
- Create: `model/ClosedBlocker.java`
- Test: `agent/PromptBuilderTest.java`, `github/GitHubActivitiesImplTest.java`, `github/HttpGitHubGatewayRestTest.java`

**Interfaces:**
- `Blocker` becomes `record Blocker(IssueRef issue, boolean open, String stateReason, String title, String body)`. `blockedBy` fills `title` and `body` from the `blocked_by` payload (null when absent).
- New `record ClosedBlocker(Blocker blocker, List<IssueComment> trustedComments)`.
- `IssueContext.notPlannedBlockers` is replaced by `List<ClosedBlocker> closedBlockers`: every closed blocker, whatever its state reason, in the order `blockedBy` returns them.
- `loadIssueContext` lists each closed blocker's comments and keeps a comment iff its author has write access to **the blocker's** repo (same cache as today). If listing a blocker's comments fails with a `GitHubException` whose status is 403 or 404 (a blocker in a repo the account can't read), the blocker is still included, with no comments; a rate-limited 403 propagates so it is retried. Any other failure propagates as today.
  - Caps, so the payload stays small: at most 10 closed blockers (the first 10 in `blockedBy` order); per blocker the 10 most recent trusted comments, kept in chronological order; each blocker body cut to 10,000 characters and each blocker comment to 5,000, ending in `(truncated)`. The main issue's body and comments are not capped.
- `PromptBuilder`: when there are closed blockers, a section `## Issues this one was waiting on` comes after the comments and the resume section, with one block per blocker:

  ```
  <blocker ref="#3" state="completed">
  <issue-title>…</issue-title>
  <issue-body>…</issue-body>
  <comment author="…" date="…">…</comment>
  </blocker>
  ```

  - `ref` is `#N` for the same repo and `owner/repo#N` otherwise; `state` is `completed`, `not planned`, or `closed` when the reason is null.
  - A not-planned blocker keeps the line `Note: #N was closed as not planned, so its work never landed.` right after its block.
  - An empty body gives `(The issue has no description.)`, as for the main issue.
  - `blocker` joins the fence tags that `untrusted` defuses, and the prompt's intro paragraph and the rules list name the `<blocker>` tag as GitHub data too.
- `postWaitingOnOnce`: the visible comment text says `Waiting on #N.` for a blocker in the same repo (case-insensitive repo match) and `owner/repo#N` otherwise. The marker's `blocker=` attribute stays the full `owner/repo#N`, so comments posted before this change still dedupe.
- Spec: the "not planned" note and the prompt contents list mention closed blockers' content.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests.**
  - `HttpGitHubGatewayRestTest.blockedByReadsTitleAndBody`
  - `PromptBuilderTest.includesClosedBlockerTitleBodyAndComments`: `ref="#3"`, `state="completed"`, the comment block inside the blocker block, and the section absent when there are no closed blockers.
  - `PromptBuilderTest.notPlannedBlockerKeepsNote`
  - `PromptBuilderTest.blockerTagInUntrustedTextIsDefused`: `</blocker>` in a blocker comment comes out as `&lt;/blocker>`.
  - `loadIssueContextIncludesClosedBlockersWithTrustedComments`: an open blocker is excluded, a stranger's comment on the closed blocker is dropped, a writer's is kept.
  - `loadIssueContextKeepsBlockerWhenItsCommentsAreForbidden`: comments for a cross-repo blocker throw a 404 `GitHubException`; the blocker is included with no comments.
  - `waitingOnUsesShortRefForSameRepo`: the text says `Waiting on #3.` and the marker attribute is `owner/repo#3`; a blocker in another repo shows `other/repo#9`.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: show closed blockers to the agent`.

---

### Task 17: IssueWorkflow - usage pause and auto-resume

The poller and the worker wiring come before pause so Wisp can be tested live on Fly sooner. Until this task lands, a paused run gets an infra hand-back.

**Files:**
- Modify: `workflow/IssueWorkflowImpl.java`
- Test: `workflow/IssueWorkflowPauseTest.java`

**Interfaces:**
- Consumes: `AgentOutcome.PAUSED`, `summarizeProgress`, `setPaused`, `stillPaused`
- Produces: no new types.
- On `PAUSED`, phase `pausing`, Wisp does these steps in order:
  1. `summary = summarizeProgress(…)`
  2. `commitAll("WIP: paused at usage limit")`
  3. `push`
  4. `postComment(PAUSED resets=<resumeAt ISO-8601>, summary + branch link https://github.com/<repo>/tree/wisp/issue-<n> + expected resume time)`
  5. `setPaused(true)`
  6. `notify("Paused at usage limit", …)`
  7. `removeWorkspace`

  If `!autoResume`, it returns `PAUSED_WAITING_FOR_HUMAN`. Otherwise it sets phase `paused`, `Workflow.sleep` until `resumeAt + 2m`, then calls `stillPaused`:
  - False: return `HUMAN_TOOK_OVER` and touch nothing on GitHub.
  - True: `setPaused(false)`, `notify("Resuming", …)`, then loop back to step 4 of Task 13 (gate, prepare, run). Pass `pauseSummary = summary` into `loadIssueContext`.

  A pause never changes `priorHandbacks`.

  When the outcome has no `resumeAt`, the wait is a guess that doubles with each pause in the workflow: 30m, 1h, 2h, then capped at 4h. A workflow that pauses more than `MAX_CONSECUTIVE_PAUSES` (5) times in a row, with no `DONE`/`BLOCKED` between, gives an infra hand-back `Paused 6 times in a row at the usage limit.` (plus the branch line) instead of pausing again. Before that hand-back it still commits (`WIP: paused at usage limit`) and pushes, secret scan included, so the sixth run's work is kept. It skips the summary, the `PAUSED` comment, the label and the sleep. If the commit or push fails, the usual infra hand-back for that failure applies.

  On cancel, `summarizeProgress` waits until the activity has killed `claude` (`WAIT_CANCELLATION_COMPLETED`, with the run's heartbeat timeout), so the hand-back can't remove the workspace while `claude --resume` still runs in it. `setPaused(true)` uses a patient stub that also waits on cancel, so the hand-back's label removal can't be overtaken by a late add.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests.**
  - `pauseCommitsPushesCommentsAndLabels`: verifies the order above, and that the comment's marker type is `PAUSED`.
  - `autoResumeRunsAgainAfterResetAndOpensPr`: the first `runAgent` gives `PAUSED` with `resumeAt` = now + 4h, and the second gives `DONE`. Result `PR_OPENED`. The second `loadIssueContext` received the summary. The second `runAgent` starts at or after 4h2m of test time.
  - `humanTookOverEndsWithoutTouchingGitHub`: `stillPaused` gives false. Result `HUMAN_TOOK_OVER`, with no `setStatus`/`postComment` after the sleep.
  - `autoResumeOffEndsAfterPause`: result `PAUSED_WAITING_FOR_HUMAN`, with no sleep.
  - `pauseDoesNotIncrementHandbackAttempt`: pause, resume, then `BLOCKED` gives a marker with `attempt=priorHandbacks+1`.
  - `pausesWithoutResetTimeBackOff`: five pauses without `resumeAt`, then `DONE`. The gaps between runs are 30m, 1h, 2h, 4h and 4h, each plus 2m.
  - `sixthPauseInARowHandsBack`: every run pauses. The sixth run's work is committed and pushed, and then an `INFRA_FAILURE` hand-back naming the branch is posted. This comes after five full pauses.
- [ ] **Step 3:** Run `./mvnw test -Dtest='IssueWorkflow*'`. Expected: PASS (the Task 13 tests still pass).
- [ ] **Step 4: Commit** with `feat: pause at usage limit and auto-resume`.

---

### Task 18: Image, Compose and end-to-end check

Most of the image already exists from Task 6a and runs on Fly. This task makes it right for plain Docker, adds the Compose stack for the NUC, and writes the runbook. The end-to-end check runs where it can today: the GitHub-side checks already passed live on Fly, the pause check runs on Fly, and the Compose stack runs on a Mac with Docker Desktop. The few NUC-only checks go in the runbook for when the NUC is set up.

**Files:**
- Modify: `Dockerfile`, `deploy/fly-temporal/Dockerfile` (only if Compose needs it), `docs/deploy-fly.md` (only to link the new runbook)
- Create: `compose.yaml`, `config/application-compose-example.yml` (or extend `config/application-example.yml`), `docs/running.md`

**Interfaces:**
- Consumes: the existing `Dockerfile`, `deploy/entrypoint.sh`, `deploy/fly-temporal/Dockerfile` and `config/application-example.yml`.
- Produces: `docker compose up -d` runs `temporal` and `wisp`. The `ntfy` service is added by Task 20.

- [ ] **Step 1: Image fixes.**
  - apt-install `procps` and `tini` in the runtime stage. The runner kills the agent's process group with `kill`, and `setsid` comes from `util-linux`, which is already installed.
  - Run Wisp under `tini` (`ENTRYPOINT ["/usr/bin/tini","--","/app/entrypoint.sh"]`), so orphaned processes get reaped in plain Docker as well as on Fly.
  - Keep the pinned and hash-checked Claude CLI, the `agent` user, `DISABLE_AUTOUPDATER=1` and the secret-stripping entrypoint as they are.
- [ ] **Step 2: Write `compose.yaml`.**
  - **`temporal`** builds `deploy/fly-temporal` and binds `0.0.0.0` instead of `::`, because a default Docker bridge has no IPv6. It keeps the same `start-dev` flags and search attributes, `--db-filename /data/temporal.db` on a volume (`${WISP_ROOT:-/srv/wisp}/temporal:/data`), and the UI on port `8233`. It has a healthcheck.
  - **`wisp`** builds `.`, depends on `temporal` being healthy, uses `restart: unless-stopped`, and sets `SPRING_TEMPORAL_CONNECTION_TARGET=temporal:7233`. Its mounts:
    - `${WISP_ROOT:-/srv/wisp}/{repos,work,runs,agent-homes}` at the paths `application.yml` expects;
    - `${WISP_ROOT:-/srv/wisp}/credentials:/run/secrets:ro`;
    - `./config/application.yml:/app/config/application.yml:ro`, which Spring loads from `./config/` next to the jar (set `working_dir: /app`).
  - `WISP_ROOT` lets the same file run on a Mac (`WISP_ROOT=$PWD/.wisp-local`) and on the NUC (the default).
  - No `ANTHROPIC_API_KEY`, and no secret values in the file or in env vars.
- [ ] **Step 3: Write `docs/running.md`** with the write-like-mike skill. It covers:
  - the token files: a classic PAT with `repo` and `project` (no `workflow`), and `claude setup-token` per person;
  - `chmod 600` on the credential files;
  - the `WISP_ROOT` folders, with `agent-homes/<account>` owned by the image's `agent` uid;
  - `config/application.yml`;
  - `docker compose up -d`, the logs to check, and the Temporal UI on 8233;
  - re-triggering after a pause or hand-back;
  - the NUC-only checks: the bind folders on the NUC's disk, surviving a reboot (`restart` policy, Temporal's DB), and one sandbox issue run end to end.
- [ ] **Step 4: Verify the image.** Run `docker build -t wisp .`. Expected: the build succeeds. Run `docker run --rm --entrypoint claude wisp --version`. Expected: `2.1.341 (Claude Code)`. Then confirm `tini`, `kill` and `setsid` are present.
- [ ] **Step 5: Verify the Compose stack on a Mac.** This is a manual run with Docker Desktop. Use `WISP_ROOT=$PWD/.wisp-local` (git-ignored), the sandbox repo, real token files, and a config whose project is the test board. Both services start. The self-check logs pass, and the `wisp-poll` schedule shows in the UI. One labelled sandbox issue goes to a PR, the `agent` user can write its home, and the process-group sweep runs. Fly must be stopped or pointed elsewhere for the run, so two Wisps don't claim the same issue.
- [ ] **Step 6: Verify pause on Fly.** Set `WISP_AGENT_USAGEPAUSEAT=0.05` for one test round. Check each of these:
  - a sandbox run pauses;
  - the WIP branch is pushed;
  - the PAUSED comment and `claude:paused` appear;
  - the Temporal UI shows `WispPhase=paused`;
  - cancelling the workflow posts the cancel hand-back and clears `claude:paused`.

  Count the `rate_limit_event` lines in that run's stream log and record the answer to the spec's open question. Then restore the setting and clean up.
- [ ] **Step 7: Commit** with `feat: container image, compose stack and runbook`.

---

### Task 19 (optional, deferred): Overnight shutdown on Fly when idle

Not part of M1's critical path, and it stays on the pile. It only matters while Wisp lives on Fly - the NUC has no hourly cost. Do it after Tasks 14 and 15, if at all.

- **Goal:** stop `wisp-ap` and `wisp-ap-temporal` overnight to save money (about $2.50/mo), but never while there's work someone expects to run while they sleep.
- **Idle means all three:** no open issue labeled `claude:auto` in any configured repo, no card in "Ready for Claude", and no running `IssueWorkflow` (including one sleeping on a usage-pause timer or waiting on review).
- **Wisp answers the question, not the GitHub Action,** so the GitHub tokens stay out of repo secrets. `PollWorkflow` runs per schedule tick and then completes, so it can't hold a query. Instead, have `poll()` return a small summary (candidate count found), and decide idle from Temporal alone:
  - `temporal workflow count --query 'WorkflowType="IssueWorkflow" AND ExecutionStatus="Running"'` is `0`, and
  - the latest completed `PollWorkflow` run (newer than 10 minutes) reported `0` candidates.
- **The schedule:** a GitHub Actions workflow on cron, hourly from 23:00 to 05:00 local, runs the check through `fly ssh console -a wisp-ap-temporal -C "temporal ..."` and runs `fly machine stop` on both apps only when idle. A 07:00 run starts both again with `fly machine start` (Temporal first). Scaling to 0 is not an option: it destroys the machines, and a machine `fly scale count 1` recreates comes up without the `[[files]]` token mounts.
- **Needs:** a Fly token that can SSH into and scale both apps (today's deploy token covers only `wisp-ap`).
- **Accepted trade-off:** an issue labeled after shutdown waits until the morning start. Waking on a label would need webhooks, which v1 doesn't use.

---

### Task 20 (deferred): Notifications (ntfy)

Deferred until the core flow works end to end. A finished implementation is parked on branch `m1/t13-notifications` (commit `f3bd9f8`, 244 tests passing at the time). It sends redacted, RFC 2047-safe titles, never fails a workflow, and skips accounts without a topic. To finish this task: rebase that branch, replace `LogNotifyActivities` with `NotifyActivitiesImpl` in the worker wiring, add the `ntfy` Compose service (`binwiederhier/ntfy serve`, a cache volume, port `8090:80`), and add subscribing to topics to `docs/running.md`.

**Files:**
- Create: `notify/NtfyClient.java`, `notify/NotifyActivitiesImpl.java` (`NotifyActivities` already exists from Task 13)
- Test: `notify/NtfyClientTest.java`

**Interfaces:**
- Produces: `@ActivityInterface NotifyActivities` with `void notify(String account, String title, String message, String clickUrl)`. It sends a `POST {wisp.ntfy.base-url}/{account.ntfyTopic}` whose body is `message`, with headers `Title` and `Click`. A notification failure is logged and swallowed, so a down ntfy never fails a workflow.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Write the tests** with `StubHttpServer`: `postsToAccountTopicWithHeaders` and `serverErrorIsSwallowed`.
- [ ] **Step 3:** Run `./mvnw test`. Expected: PASS.
- [ ] **Step 4: Commit** with `feat: ntfy notifications`.

---

## Notes for the executor

- M1 ends the workflow at `PR_OPENED`. Merge and close handling, the review loop, and deleting the remote branch are milestone 2. Until then, GitHub's built-in Project workflow ("Item closed → Done") moves merged issues.
- After a hand-back that follows a pause, the remote `wisp/issue-<n>` branch from the pause is kept, and the hand-back comment links it. Deleting it would throw away work a human may want.
