# Local release checks

The 0.1.0 distribution was built on Apple Silicon with JDK 21, Gradle 8.5 and the IC 2021.1 SDK. Its ZIP SHA-256 is `119bb13b25c7ec788e6f577bf639dc18dd535d7ba5054f3b0f2dbd57d5016cdf` (1,299,194 bytes). The packaged Java classes target Java 11. The registration audit found 79 implementation classes and no missing classes. MIT license files are included.

| IDE | Build | Fixture results | Plugin Verifier 1.411 | API usages scheduled for removal / deprecated / experimental |
|---|---|---|---|---|
| IC 2021.1 | 211.6693.111 | 318 passed | Compatible | 0 / 0 / 1 |
| IC 2022.3.3 | 223.8836.41 | 318 passed | Compatible | 0 / 3 / 1 |
| IC 2023.3.8 | 233.15619.7 | 318 passed | Compatible | 40 / 3 / 1 |
| IC 2024.3.6 | 243.26574.91 | 318 passed | Compatible | 40 / 3 / 1 |
| IC 2025.2.4 | 252.27397.103 | 318 passed | Compatible | 40 / 3 / 1 |
| IU 2026.2.3 | 262.10968.63 | Desktop sample only | Compatible | 40 / 13 / 1 |

All five fixture runs completed 50 suites / 318 tests each (1,590 total) with zero failures, errors or skips. A Compatible verdict checks binary compatibility. It does not test workflows, certify every intervening build or guarantee Marketplace approval. Review API removal notices before increasing the supported build range.

## Offline reproduction

Provide already cached Gradle dependencies, the baseline SDK, an official standalone verifier JAR, and local SDK directories with their original contents. Put the four intermediate SDKs under `build/compat/<version>`. Set `JAVA_HOME`, `GRADLE_HOME`, `IC_2021`, `IU_2026` and `VERIFIER_JAR` to local paths. On macOS use the IDE Contents directory. Run at the repository root. Avoid Gradle clean while retaining local SDKs under build.

```bash
set -e
"$GRADLE_HOME/bin/gradle" test verifyPlugin buildPlugin --offline --no-daemon --rerun-tasks
zip=build/distributions/mybatis-openhelper-0.1.0.zip
for v in 2022.3.3 2023.3.8 2024.3.6 2025.2.4; do
    python3 qa/run-fixtures.py "$v" "$GRADLE_HOME" "$zip"
done
bash qa/verify-local.sh "$VERIFIER_JAR" "$zip" "$IC_2021" \
    build/compat/2022.3.3 build/compat/2023.3.8 build/compat/2024.3.6 \
    build/compat/2025.2.4 "$IU_2026"
```

The macOS arm64 fixture helper uses a fresh directory per run and extracts the packaged instrumented JAR. It adapts the copied test harness for changed editor event constructors, module indexing and dumb mode simulation, using JUnit from IC 2023.3.8 and opentest4j from Gradle 8.5. No fixture is excluded. Test reports are in each printed directory under `build/test-results/test`. The verifier script requires a separate Compatible verdict for every IDE and stores reports under `build/compat/reports`.

## Desktop acceptance

On IU 262, an isolated sample project and a local test-only startup activity exercised the packaged plugin. The desktop harness is excluded from distribution. Both plain XML and the official HTTPS MyBatis mapper DTD passed. The sandbox JARs matched the ZIP byte for byte.

1. Open the XML statement for `demo.UserMapper.lookupUser`. Resolve the Java method from the beginning, last character and closing quote. Verify its reverse statement target and SQL preview using positional bindings 42 and 7.
2. Run real Java rename processing through `fetchUser`, `findAnAccountByIdentifier`, `get` and back to `lookupUser`. Check both files, navigation and rendered SQL after each step without manual saves.
3. Invoke the IDE member rename handler on the XML id. Type `fetchUser`, finish the live template and repeat in reverse. Verify the declaration target immediately and on the next event. Wait for the actual Java rename before checking synchronized PSI, SQL preview and reverse lookup.

The desktop probe finishes the template via its API and additionally drives the real CRUD and Mapper-test preview dialogs: cancel writes nothing, Apply Changes creates the generated Entity/Mapper/XML or test file, and the existing schema tree, SQL Lab bindings/reset, interleaved log conversion, offline replay, EXPLAIN parsing and slow-SQL diagnosis all pass with the final ZIP. A separate macOS UI automation run on IU 2026.2.3 used Shift+F6 on the XML id, Enter and one immediate Cmd+B. It reached the renamed Java method on both lookupUser → fetchUser and the return rename. Coverage excludes other operating systems, theme and scaling combinations, third-party plugins and exhaustive dialog testing. No publishing or account operations are part of these checks.
