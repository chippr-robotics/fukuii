# Contributing to Fukuii

Thank you for your interest in contributing to Fukuii! This document provides guidelines and instructions to help you contribute effectively.

## Table of Contents

- [Code of Conduct](#code-of-conduct)
- [Getting Started](#getting-started)
- [Development Workflow](#development-workflow)
- [Code Quality Standards](#code-quality-standards)
- [Pre-commit Hooks](#pre-commit-hooks)
- [Testing](#testing)
- [Submitting Changes](#submitting-changes)
- [Guidelines for LLM Agents](#guidelines-for-llm-agents)

## Code of Conduct

We are committed to providing a welcoming and inclusive environment for all contributors. Please be respectful and professional in all interactions.

## Getting Started

### Prerequisites

To contribute to Fukuii, you'll need:

- **JDK 25** - Required for building and running the project
- **sbt** - Scala build tool (version 1.13.0 or higher)
- **Git** - For version control
- **Optional**: Python (for auxiliary scripts)

### Scala Version Support

Fukuii is built with **Scala 3.9.0 (LTS)** at `-source:3.9`, the current long-term support line of Scala 3, providing modern language features, improved type inference, and better tooling support. The compiler flags and the warning ratchet are described in [Scala 3 build layout](scala-build.md).

### Setting Up Your Development Environment

1. **Fork and clone the repository:**
   ```bash
   git clone https://github.com/YOUR-USERNAME/fukuii.git
   cd fukuii
   ```

2. **Update submodules:**
   ```bash
   git submodule update --init --recursive
   ```

3. **Verify your setup:**
   ```bash
   sbt compile
   ```

### Quick Start with GitHub Codespaces

For the fastest setup, use GitHub Codespaces which provides a pre-configured development environment. See [Codespaces Setup](codespaces.md) for details.

## Development Workflow

1. **Create a feature branch:**
   ```bash
   git checkout -b feature/your-feature-name
   ```

2. **Make your changes** following our [Code Quality Standards](#code-quality-standards)

3. **Test your changes** thoroughly

4. **Run pre-commit checks** (see below)

5. **Commit your changes** with clear, descriptive commit messages

6. **Push and create a Pull Request**

## Code Quality Standards

Fukuii uses several tools to maintain code quality and consistency:

### Code Formatting with Scalafmt

We use [Scalafmt](https://scalameta.org/scalafmt/) for consistent code formatting. Configuration is in `.scalafmt.conf`.

**Format your code:**
```bash
sbt formatAll
```

**Check formatting without changes:**
```bash
sbt formatCheck
```

`sbt scalafmtAll` and `sbt scalafmtCheckAll` cover the root project only: the root has no `aggregate`, so they skip `bytes`, `crypto`, `rlp`, `scalanet` and `scalanetDiscovery`. `formatAll` and `formatCheck` (see "Combined Commands") cover every module. The scalafmt version is pinned to 3.8.3 in `.scalafmt.conf`.

### Static Analysis with Scalafix

We use [Scalafix](https://scalacenter.github.io/scalafix/) for automated code refactoring and linting. Configuration is in `.scalafix.conf`.

**Apply Scalafix rules:**
```bash
sbt scalafixAll
```

**Check Scalafix rules without changes:**
```bash
sbt scalafixAll --check
```

These run on the root project; `formatAll` and `formatCheck` also run scalafix on `bytes`, `crypto` and `rlp`, but not on `scalanet` or `scalanetDiscovery`. The tree has had no scalafix findings since spec 020 PR 6b, so a finding is new and should be fixed, not suppressed. `return` is banned (`DisableSyntax.noReturns`), as are Scala 2 wildcard imports (`import x._`): write `import x.*`.

**Test files and scalafix's parser.** scalafix 0.14.9 bundles scalameta 4.17.4, which cannot parse a fewer-braces template opened on a continuation line, such as `it should "x" in` followed by `new X:` on the next line. Write `in (new X: ... )` with parentheses instead. See `.claude/agent-protocols/testing-protocol.md` for the details.

### Static Bug Detection with Scapegoat

We use [Scapegoat](https://github.com/scapegoat-scala/scapegoat) for static code analysis to detect common bugs, anti-patterns, and code smells. Configuration is in `build.sbt`.

**Run Scapegoat analysis:**
```bash
sbt runScapegoat
```

This generates both XML and HTML reports in `target/scala-3.9.0/scapegoat-report/`. The HTML report is especially useful for reviewing findings in a browser.

**Note**: Scapegoat automatically excludes generated code (protobuf files, BuildInfo, etc.) from analysis.

### Code Coverage with Scoverage

We use [Scoverage](https://github.com/scoverage/sbt-scoverage) for measuring code coverage during test execution. Configuration is in `build.sbt`.

**Run tests with coverage:**
```bash
sbt testCoverage
```

This will:
1. Enable coverage instrumentation
2. Run all tests across all modules
3. Generate coverage reports in `target/scala-3.9.0/scoverage-report/`
4. Aggregate coverage across all modules

**Coverage reports locations:**
- HTML report: `target/scala-3.9.0/scoverage-report/index.html`
- XML report: `target/scala-3.9.0/scoverage-report/cobertura.xml`

**Coverage thresholds:**
- Minimum statement coverage: 70%
- Coverage check will fail if minimum is not met

**Note**: Scoverage automatically excludes:
- Generated protobuf code
- BuildInfo generated code
- All managed sources

### Combined Commands

**Format and fix all code (recommended before committing):**
```bash
sbt formatAll
```
This compiles, then runs scalafix and scalafmt on `bytes`, `crypto`, `rlp` and the root, and scalafmt on `scalanet` and `scalanetDiscovery`. It rewrites files, so read the diff afterwards.

**Check all formatting and style (runs in CI):**
```bash
sbt formatCheck
```
The read-only form of `formatAll`; CI runs it in the required "Test and Build" job.

**Prepare for PR submission (compile, format, and test):**
```bash
sbt pp
```
`pp` compiles, runs scalafmt on `bytes`, `crypto`, `rlp` and the root, then runs `rlp / test`, `testQuick` and `IntegrationTest / test`. It does not run scalafix, so run `sbt formatCheck` as well.

### Scala 3 Development

Fukuii uses **Scala 3.9.0 (LTS)** and **JDK 25 (LTS)** exclusively. The migration from Scala 2.13 and JDK 17 was completed in October 2025.

**Key Scala 3 Features in Use:**
- Native `given`/`using` syntax for implicit parameters
- Union types for flexible type modeling
- Opaque types for zero-cost abstractions
- Improved type inference
- Native derivation (no Shapeless dependency)

**Build and Test:**
```bash
sbt compile-all  # Compile all modules
sbt testAll      # Run all tests
```

**Notes:**
- The project is Scala 3 only (no cross-compilation)
- All dependencies are Scala 3 compatible
- CI pipeline tests on Scala 3.9.0 with JDK 25
- The build compiles with `-source:3.9`; from 0.11.0 the published modules (`bytes`, `crypto`, `rlp`, `scalanet`, `scalanetDiscovery`) carry Scala 3.9 TASTy, so a project still on Scala 3.3 cannot consume them
- See [INF-001: Scala 3 Migration](../adr/infrastructure/INF-001-scala-3-migration.md) for the architectural decision
- See [Migration History](../historical/MIGRATION_HISTORY.md) for details on the completed migration

## Pre-commit Hooks

To ensure code quality, we strongly recommend setting up pre-commit hooks that automatically check your code before each commit.

### Option 1: Manual Git Hook (Recommended)

Create a pre-commit hook that runs formatting and style checks:

1. **Create the hook file:**
   ```bash
   cat > .git/hooks/pre-commit << 'EOF'
   #!/bin/bash
   
   echo "Running pre-commit checks..."
   
   # Run the same format and scalafix check as CI (every module)
   echo "Checking code formatting with scalafmt and scalafix..."
   sbt formatCheck
   if [ $? -ne 0 ]; then
     echo "❌ Format check failed. Run 'sbt formatAll' to fix."
     exit 1
   fi
   
   echo "✅ All pre-commit checks passed!"
   EOF
   ```

2. **Make it executable:**
   ```bash
   chmod +x .git/hooks/pre-commit
   ```

### Option 2: Auto-fix Pre-commit Hook

This variant automatically fixes formatting issues before committing:

```bash
cat > .git/hooks/pre-commit << 'EOF'
#!/bin/bash

echo "Running pre-commit auto-fix..."

# Auto-format and auto-fix every module (scalafmt, and scalafix where it runs)
echo "Auto-formatting with scalafmt and scalafix..."
sbt formatAll

# Add any formatted files back to the commit
git add -u

echo "✅ Pre-commit auto-fix complete!"
EOF

chmod +x .git/hooks/pre-commit
```

### Option 3: Quick Check Hook (Faster)

For a faster pre-commit check that only validates changed files:

```bash
cat > .git/hooks/pre-commit << 'EOF'
#!/bin/bash

echo "Running quick pre-commit checks..."

# Get list of staged Scala files
STAGED_SCALA_FILES=$(git diff --cached --name-only --diff-filter=ACM | grep '\.scala$')

if [ -z "$STAGED_SCALA_FILES" ]; then
  echo "No Scala files to check."
  exit 0
fi

echo "Checking formatting of staged files..."
for file in $STAGED_SCALA_FILES; do
  if [ -f "$file" ]; then
    # Check if file is formatted (scalafmt will exit non-zero if formatting would change it)
    if ! sbt "scalafmt --test $file" > /dev/null 2>&1; then
      echo "❌ $file is not formatted. Run 'sbt scalafmtAll' to fix."
      exit 1
    fi
  fi
done

echo "✅ Quick pre-commit checks passed!"
EOF

chmod +x .git/hooks/pre-commit
```

### Bypassing Pre-commit Hooks

If you need to bypass the pre-commit hook in an emergency (not recommended):
```bash
git commit --no-verify -m "Your commit message"
```

### IDE Integration

Most IDEs support automatic formatting on save:

#### IntelliJ IDEA
1. Install the Scalafmt plugin
2. Go to `Settings → Editor → Code Style → Scala`
3. Select "Scalafmt" as the formatter
4. Enable "Reformat on file save"

#### VS Code
1. Install the Metals extension
2. Enable format on save in settings:
   ```json
   {
     "editor.formatOnSave": true,
     "[scala]": {
       "editor.defaultFormatter": "scalameta.metals"
     }
   }
   ```

## Testing

Always run tests before submitting your changes:

**Run all tests:**
```bash
sbt testAll
```

**Run tests by tier (TEST-002):**
```bash
# Tier 1: Essential tests (< 5 min)
sbt testEssential

# Tier 2: Standard tests with coverage (< 30 min)
sbt testCoverage

# Tier 3: Comprehensive tests (< 3 hours)
sbt testComprehensive
```

**Run specific module tests:**
```bash
sbt bytes/test
sbt crypto/test
sbt rlp/test
sbt test
```

**Run integration tests:**
```bash
sbt "IntegrationTest / test"
```

### Async Testing Best Practices

When writing tests for actor-based code using Pekko/Akka TestKit, follow these patterns to avoid flaky tests:

**✅ DO: Use TestKit patterns for waiting**
```scala
// Wait for a message with timeout
probe.expectMsg(5.seconds, expectedMessage)

// Wait for any message of a type
probe.expectMsgClass(classOf[MyMessage])

// Wait for a condition to become true
awaitCond(someCondition, 5.seconds)

// Verify no messages are received
// Note: Use this on probes that receive messages FROM the actor under test
// to verify it doesn't send unexpected messages
probe.expectNoMessage(1.second)
```

**❌ DON'T: Use Thread.sleep**
```scala
// NEVER do this - creates flaky tests
Thread.sleep(1000)
// Check some condition
```

**Why?** `Thread.sleep` makes tests:
- **Flaky**: Timing can vary based on system load
- **Slow**: You wait the full duration even if the condition is met earlier
- **Unreliable**: No guarantee the actor has finished processing

**Use ScalaTest's `eventually` for polling conditions:**
```scala
import org.scalatest.concurrent.Eventually._
import org.scalatest.time.{Seconds, Span}

eventually(timeout(Span(5, Seconds))) {
  // Condition that should eventually become true
  stateChecker() shouldBe expectedValue
}
```

### Actor IO Error Handling with Cats Effect

When using Cats Effect `IO` with actors, follow this pattern to ensure deterministic error propagation:

**✅ DO: Use explicit error handling with `IO.attempt` and `Status.Failure`**
```scala
import org.apache.pekko.actor.Status

private def pipeToRecipient[T](recipient: ActorRef)(task: IO[T]): Unit = {
  implicit val ec = context.dispatcher
  
  // Convert IO[T] into Future[Either[Throwable, T]] for explicit error handling
  val attemptedF = task.attempt.unsafeToFuture()
  
  // Map Left(ex) -> Status.Failure(ex) so recipients get a clear Failure message
  val mappedF = attemptedF.map {
    case Right(value) => value
    case Left(ex)     => Status.Failure(ex)
  }
  
  mappedF.pipeTo(recipient)
}

// Usage: piping to external actors (e.g., sender)
case GetSomething =>
  pipeToRecipient(sender())(fetchSomething())

// Usage: piping to self (requires Status.Failure handler)
case StartAsyncOperation =>
  pipeToRecipient(self)(performOperation())

case Status.Failure(ex) =>
  log.warning("Async operation failed: {}", ex.getMessage)
  // Handle failure appropriately
```

**❌ DON'T: Use `onError` with `unsafeToFuture().pipeTo()`**
```scala
// NEVER do this - creates race conditions and flaky tests
task
  .onError(ex => IO(log.error(ex, "Error message")))
  .unsafeToFuture()
  .pipeTo(recipient)
```

**Why?** The `onError` approach causes:
- **Race conditions**: Logging and error delivery timing is non-deterministic
- **Flaky tests**: Tests that simulate errors may pass or fail unpredictably
- **Unclear contract**: The error handling isn't explicit in the code

**For more information:**
- [Actor IO Error Handling Pattern (INF-004)](../adr/infrastructure/INF-004-actor-io-error-handling.md)

**For more information on test strategy and KPI baselines:**
- [Test Suite Strategy and KPIs (TEST-002)](../adr/testing/TEST-002-test-suite-strategy-and-kpis.md)
- [Testing Documentation](../testing/README.md)
- [KPI Baselines](../testing/KPI_BASELINES.md)
- [KPI Monitoring Guide](../testing/KPI_MONITORING_GUIDE.md)

## Submitting Changes

1. **Ensure all checks pass:**
   ```bash
   sbt pp  # Runs format, style checks, and tests
   ```

2. **Commit your changes:**
   - Use clear, descriptive commit messages
   - Reference relevant issue numbers (e.g., "Fix #123: Description")
   - Keep commits focused and atomic

3. **Push your branch:**
   ```bash
   git push origin feature/your-feature-name
   ```

4. **Create a Pull Request:**
   - Provide a clear description of your changes
   - Reference any related issues
   - Ensure all CI checks pass
   - Be responsive to review feedback

### Pull Request Guidelines

- **Title**: Clear and descriptive (e.g., "Add support for EIP-1559" or "Fix memory leak in RPC handler")
- **Description**: Explain what changes were made and why
- **Testing**: Describe how you tested your changes
- **Documentation**: Update relevant documentation if needed
- **Breaking Changes**: Clearly mark any breaking changes
- **Changelog**: Do not edit `CHANGELOG.md`. Add a fragment, `changelog.d/<id>.<section>.md` (`<id>` the
  backlog id, PR number or a slug; `<section>` `security`, `breaking`, `changed`, `added`, `deprecated`,
  `removed`, `fixed` or `known-issues`), holding the bullet as it would appear under `[Unreleased]`; see
  `changelog.d/README.md`. Check it with `python3 -I scripts/changelog/assemble.py --check`. Fragments are
  merged into `CHANGELOG.md` at release prep, so parallel PRs no longer conflict there.

### Continuous Integration

Our CI pipeline automatically runs on Scala 3.9.0:
- ✅ Compilation (`compile-all`)
- ✅ Code formatting checks (`formatCheck` - includes scalafmt + scalafix)
- ✅ Static bug detection (`runScapegoat`)
- ✅ Test suite with code coverage (`testCoverage`)
- ✅ Coverage reports (published as artifacts)
- ✅ Build artifacts (`assembly`, `dist`)

All checks must pass before a PR can be merged.

### Releases and Supply Chain Security

Fukuii uses an automated one-click release process with full traceability.

When a release is created (via git tag `vX.Y.Z`), the release workflow automatically:
- ✅ Builds distribution package (ZIP) and assembly JAR
- ✅ Writes the release notes from the commits since the last tag
- ✅ Creates Software Bill of Materials (SBOM) in CycloneDX format
- ✅ Attaches all artifacts to GitHub release
- ✅ Builds and publishes container images to `ghcr.io/chippr-robotics/fukuii`
- ✅ Signs images with [Cosign](https://docs.sigstore.dev/cosign/signing/overview/) (keyless, GitHub OIDC)
- ✅ Generates SLSA Level 3 provenance attestations
- ✅ Outputs immutable digest references for tamper-proof deployments
- ✅ Closes matching milestone

**Release Artifacts:**
Each release includes:
- Distribution ZIP with scripts and configs
- Standalone assembly JAR
- Release notes from the commits since the last tag
- SBOM (Software Bill of Materials)
- Signed Docker images with provenance

**Making a Release:**
```bash
# The version is counted from git; the dispatch tags it (.github/VERSIONING.md)
gh workflow run auto-version.yml --ref staging -f increment_type=minor   # or patch, major
```

**Verify Release Images:**
```bash
cosign verify \
  --certificate-identity-regexp=https://github.com/chippr-robotics/fukuii \
  --certificate-oidc-issuer=https://token.actions.githubusercontent.com \
  ghcr.io/chippr-robotics/fukuii:v1.0.0
```

**Release Drafter:**
Release notes are automatically drafted as PRs are merged. Use descriptive commit messages with prefixes:
- `feat:` for features
- `fix:` for bug fixes
- `security:` for security fixes
- `docs:` for documentation

See the [CI/CD Documentation](ci-cd.md) for detailed release process documentation.

## Guidelines for LLM Agents

This section provides rules, reminders, and prompts for LLM agents (AI coding assistants) working on this codebase to ensure consistency and quality.

### Agent Roles

We have specialized agents with different areas of expertise:
- **wraith 👻**: Hunts down compilation errors and Scala 3 migration issues
- **mithril ✨**: Transforms code using modern Scala 3 features
- **ICE 🧊**: Manages large-scale migrations and strategic planning
- **eye 👁️**: Ensures comprehensive testing and validation
- **forge 🔨**: Handles consensus-critical code (EVM, mining, crypto)
- **herald 🧭**: Fixes network protocol and peer communication issues
- **Morgoth 🎯**: Shepherds all agents with process discipline and quality verification

See [Agent Labels](https://github.com/chippr-robotics/fukuii/blob/main/.github/AGENT_LABELS.md) for detailed descriptions. The agents are implemented as [Claude subagents](https://github.com/chippr-robotics/fukuii/tree/main/.claude/agents/) (`forge`, `eye`, `wraith`, `herald`, `mithril`); the Morgoth and ICE coordination roles are documented in [CLAUDE.md](https://github.com/chippr-robotics/fukuii/blob/main/CLAUDE.md), which the main session uses to orchestrate them.

### Core Principles (Guided by Morgoth)

1. **Keep Documentation Essential**: Focus on clarity and brevity. Avoid unnecessary verbosity or redundant explanations.
2. **Consistency Over Innovation**: Follow existing patterns in the codebase rather than introducing new approaches.
3. **Minimal Changes**: Make the smallest possible changes to achieve the goal. Don't refactor unrelated code.
4. **Verify Before Proceeding**: When anything fails, stop and analyze before trying another approach.
5. **Incremental Progress**: Make 3 changes, then verify. Don't accumulate unverified work.

### Rules

1. **Code Style**
   - Always run `sbt formatAll` before committing
   - Follow existing Scala idioms and patterns in the codebase
   - Use the same naming conventions as surrounding code
   - Keep line length under 120 characters (configured in `.scalafmt.conf`)

2. **Testing**
   - Write tests that match the existing test structure and style
   - Run `sbt testAll` to verify all tests pass
   - Don't modify unrelated tests unless fixing a bug
   - Integration tests go in `src/it/`, unit tests in `src/test/`

3. **Documentation**
   - Update documentation when changing public APIs
   - Keep comments concise and focused on "why" not "what"
   - Don't add comments for self-explanatory code
   - Update README.md for user-facing changes

4. **Package Structure**
   - All code uses package prefix `com.chipprbots.ethereum`
   - Previously used `io.iohk.ethereum` (from Mantis/IOHK) — update if found
   - Configuration paths use `fukuii` namespace (not `mantis`)

5. **Dependencies**
   - Don't add dependencies without justification
   - Check for security vulnerabilities before adding dependencies
   - Prefer libraries already in use in the project

### Reminders

- **JDK Compatibility**: Code must work on JDK 25
- **Scala Version**: Code must compile on Scala 3.9.0 (LTS) at `-source:3.9`
- **Logging**: Use structured logging with appropriate levels (DEBUG, INFO, WARN, ERROR)
- **Logger Configuration**: Update logback configurations when adding new packages
- **Rebranding**: This is a rebrand from "Mantis" (IOHK) to "Fukuii" (Chippr Robotics) — update any remaining "mantis" or "io.iohk" references
- **Commit Messages**: Use clear, descriptive commit messages in imperative mood
- **Git Hygiene**: Don't commit build artifacts, IDE files, or temporary files

### Prompts for Common Tasks

**When working with Scala 3 code:**
```
1. Use Scala 3 native features (given/using, union types, opaque types)
2. Leverage improved type inference
3. Avoid Scala 2-style implicit conversions
4. Use native derivation instead of macro-based approaches
5. Follow Scala 3 best practices and idioms
```

**When fixing tests:**
```
1. Identify the root cause of the failure
2. Check if it's related to rebranding (mantis→fukuii, io.iohk→com.chipprbots)
3. Check logger configurations in src/test/resources/ and src/it/resources/
4. Run the specific test to verify the fix
5. Run full test suite to ensure no regressions
```

**When adding new features:**
```
1. Follow existing patterns in similar features
2. Add comprehensive tests (unit + integration if needed)
3. Update documentation (README, scaladoc)
4. Run formatCheck and linters
5. Ensure JDK 25 compatibility
```

**When refactoring:**
```
1. Keep changes minimal and focused
2. Don't mix refactoring with feature work
3. Ensure all tests pass before and after
4. Maintain backward compatibility unless breaking changes are approved
```

**When updating dependencies:**
```
1. Always use the latest stable versions to avoid future update cycles
2. Check the GitHub Advisory Database for known vulnerabilities
3. Verify compatibility with project requirements:
   - JDK 25 compatibility
   - Scala 3.9 support (primary version)
4. Test thoroughly on JDK 25
5. Update version numbers in project/Dependencies.scala
6. Document any breaking changes or migration steps
7. Update security-sensitive dependencies (Netty, BouncyCastle, etc.) to latest patch versions
```

### Quality Checklist

Before submitting a PR, verify:
- [ ] `sbt formatCheck` passes
- [ ] `sbt compile-all` succeeds
- [ ] `sbt testAll` passes (on JDK 25)
- [ ] `sbt "IntegrationTest / test"` passes for integration tests
- [ ] No new compiler warnings introduced
- [ ] Documentation updated for user-facing changes
- [ ] Commit messages are clear and descriptive
- [ ] No debugging code or print statements left in

## Additional Resources

- [📖 Hosted Documentation](https://docs.fukuii.com/) - Browsable documentation site
- [CI/CD Documentation](ci-cd.md)
- [Getting Started](../getting-started/index.md)
- [Branch Protection](branch-protection.md)
- [Architectural Decision Records](../adr/README.md)
- [Migration History](../historical/MIGRATION_HISTORY.md)
- [Static Analysis](static-analysis.md)
- [Scalafmt Documentation](https://scalameta.org/scalafmt/)
- [Scalafix Documentation](https://scalacenter.github.io/scalafix/)

## Questions or Issues?

If you have questions or run into issues:
1. Check the [GitHub Issues](https://github.com/chippr-robotics/fukuii/issues)
2. Review existing discussions
3. Open a new issue with a clear description of your question or problem

Thank you for contributing to Fukuii! 🚀
