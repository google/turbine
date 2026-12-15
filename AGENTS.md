# Turbine Guidelines

Turbine is a header compiler for Java. Repository formatting, license headers,
and static checks are enforced by presubmit and CI; this file captures the
design expectations, non-obvious invariants, and review checks that are not.

## Design & Simplicity

-   Prefer the simplest data structure and control flow that meets the bar;
    iterate instead of shipping the first over-engineered or hand-packed design.
-   Do not add defensive code for mechanisms Turbine does not use (such as
    thread-interrupt handling, speculative fallbacks, or unused wrappers).
-   Reuse existing helpers (`StringCache` instead of a second interner,
    `TurbineExecutor` `map` and `toMapWithLog` instead of custom chunking), and
    prune helpers that become dead in the same change.
-   Annotate methods called under a lock with `@GuardedBy`, add a one-line
    comment on non-obvious invariants or state re-checks after releasing a lock,
    and add reciprocal `// Keep in sync with ...` comments for paired logic.
-   Keep changes and tests proportionate. Extend existing differential harnesses
    (such as `LazyZipClassPathTest` against `bindClasspathEagerly`) instead of
    adding redundant unit tests.

## Architecture & Public API

-   Embedders such as Metalava depend on the core frontend packages without
    `lower`, `deps`, or `main`. Keep core packages decoupled from downstream
    packages, and keep optional language hooks (such as Kotlin support) gated
    when absent with no behavior change or overhead on the default Java path.
-   Avoid breaking external embedders (notably Metalava), document new `public`
    helpers (matching `///` Javadoc conventions in touched files), and do not
    add compatibility overloads for internal APIs; update callers directly.
-   Do not retain parsed declarations or ASTs unless `retainDecls` is enabled
    (beyond cases that already require them, such as annotation defaults and
    compile-time constants).
-   Update `pom.xml` when dependencies or Java source/target requirements
    change.

## Invariants & Traps

-   **Native-image GC and allocation:** Turbine runs on both the JVM and
    GraalVM native image. Under native-image Serial GC, total allocation volume
    (including short-lived allocations) determines GC count, and live-set
    reductions only pay off before a GC actually triggers. Avoid unnecessary
    allocations on hot paths, and avoid `record`-generated `equals`/`hashCode`
    (`invokedynamic`) on hot map keys in short-lived JVM runs where bootstrap
    cost matters.
-   **Classpath order is correctness:** `SimpleTopLevelIndex` and
    `LazyZipClassPath` are first-match-wins for class-vs-package collisions
    (`foo/Bar` vs. `foo/Bar/Baz`). Preserve classpath order (for example with
    `LinkedHashMap`), not just determinism.
-   **ZIP reading and file descriptors:** Close scan `FileChannel`s immediately
    after reading `Zip.CentralDirectory`, route reads through `FileChannelPool`,
    and assume embedders may never call `ClassPath.close()`. Never mutate or
    retain the `byte[]` buffer passed to `Zip.CentralDirectory.forEachEntry`,
    and write overflow-safe bounds checks (`i <= length - 8`, not
    `i + 8 <= length`).
-   **Concurrency boundaries:** `TurbineExecutor` runs up to 8 threads in
    parallelized phases. Keep `TurbineLog` and shared import-thunk memoization
    thread-safe, and avoid racy lock-free memoization on anything that can log
    diagnostics (or diagnostics can duplicate). `LazyEnv` is intentionally
    single-threaded.
-   **Parser and model traps:** `StreamLexer.translateEscapes()` instantiates a
    fresh `UnicodeEscapePreprocessor` per text block, so do not put per-file
    pre-scans in its constructor. `Type.ClassTy.classes()` can hold multiple
    `SimpleClassTy` segments or a single `Outer$Inner` binary-name segment (use
    `ClassTy.sym()` for the leaf or handle both). Implicit default constructors
    have `decl() == null` even with `retainDecls`. `TurbineError.getMessage()`
    can fail on EOF-positioned short inputs; compare `TurbineDiagnostic`s
    instead.

## Before Uploading (Self-Review & AI Review)

Check these five points before sending a change for review:

1.  Did I add code for scenarios Turbine does not use (interrupts, unused
    fallbacks, speculative overloads)?
2.  Can this be noticeably shorter using an existing helper or a simpler data
    structure?
3.  Did I leave dead helpers behind, or change a `public` API without Javadoc
    or checking Metalava?
4.  Does every subtle precondition, lock (`@GuardedBy`), or paired
    implementation have a one-line comment?
5.  Does every new test fail without the fix and avoid duplicating an existing
    harness?
