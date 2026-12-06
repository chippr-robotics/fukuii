# GitHub Codespaces Configuration for Fukuii

This directory contains the configuration for GitHub Codespaces development environment for the Fukuii Ethereum Client.

## What's Included

The devcontainer configuration sets up a complete Scala development environment with:

- **JDK 25** (Temurin distribution) - Required for building Fukuii
- **SBT 1.5.4+** - Scala Build Tool for compiling and testing
- **Scala 3.9.0** (LTS) - Primary Scala version used by the project
- **Metals** - Scala Language Server for VS Code
- **Git submodules** - Automatically initialized on container creation

## Environment Variables

The following environment variables are pre-configured:

- `FUKUII_DEV=true` - Enables developer-friendly settings (disables fatal warnings, etc.)
- `JAVA_OPTS` - JVM memory settings optimized for the build process

## Getting Started

1. Open this repository in GitHub Codespaces (click the green "Code" button and select "Open with Codespaces")
2. Wait for the container to build and initialize (first time may take a few minutes)
3. Once ready, you can start building:

```bash
# Compile all modules
sbt compile-all

# Run tests
sbt testAll

# Build distribution
sbt dist

# Format and check code (prepare for PR)
sbt pp
```

## VS Code Extensions

The following extensions are automatically installed:

- **Metals** - Scala language support with IntelliSense, refactoring, and more
- **Scala Syntax** - Syntax highlighting for Scala
- **TypeScript** - For any TypeScript tooling support

## Cache Directories

The following directories are mounted as volumes to speed up subsequent builds:

- `.ivy2` - Ivy2 dependency cache
- `.sbt` - SBT cache

These caches persist across container rebuilds, making subsequent builds much faster.

## Troubleshooting

### Metals not working

If the Metals language server doesn't start automatically:
1. Open the Command Palette (Cmd/Ctrl + Shift + P)
2. Run "Metals: Import build"
3. Wait for the import to complete

### Out of Memory Errors

If you encounter OOM errors during build:
1. `.jvmopts` gives sbt up to 6 GB of heap: the root's test sources compile in nine units (B-633), and a clean
   `compile-all` peaks at about 3.7 GB. The forked test JVM gets 3 GB (`Test / javaOptions` in `build.sbt`;
   `FUKUII_TEST_HEAP` overrides it), and so does each IntegrationTest suite's fork, which runs one at a time. sbt at its
   peak plus a test run fits a machine with 12 GB of memory.
2. Check that `SBT_OPTS` does not set `-Xmx`: the sbt launcher applies `SBT_OPTS` after `.jvmopts`, so a smaller
   `-Xmx` there wins. (`JAVA_OPTS` comes before `.jvmopts`, so the devcontainer's `-Xmx4g` does not reach sbt.)

### Build Failures

Make sure git submodules are initialized:
```bash
git submodule update --init --recursive
```

## More Information

- [Getting Started](../getting-started/index.md)
- [Main Documentation](../index.md)
- [GitHub Codespaces Documentation](https://docs.github.com/en/codespaces)
