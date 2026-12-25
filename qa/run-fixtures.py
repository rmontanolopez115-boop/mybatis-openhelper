#!/usr/bin/env python3
"""Run the packaged plugin against one local IC SDK on macOS arm64, offline."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

root = Path(__file__).resolve().parents[1]
compat = root / "build/compat"
versions = ("2022.3.3", "2023.3.8", "2024.3.6", "2025.2.4")
if len(sys.argv) != 4 or sys.argv[1] not in versions:
    sys.exit("Usage: python3 qa/run-fixtures.py VERSION GRADLE_HOME PLUGIN_ZIP")
version = sys.argv[1]
sdk = compat / version
gradle = Path(sys.argv[2]).resolve()
junit = compat / "2023.3.8/lib"
deps = [gradle / "lib/plugins/opentest4j-1.2.0.jar", junit / "junit4.jar", junit / "junit.jar"]
for required in [sdk / "product-info.json", gradle / "bin/gradle", *deps]:
    if not required.is_file():
        sys.exit(f"Missing {required}")

dest = Path(tempfile.mkdtemp(prefix=version + "-", dir=compat))
print(dest, flush=True)
shutil.copytree(root / "src", dest / "src")
for name in ("LICENSE", "settings.gradle.kts"):
    shutil.copy2(root / name, dest)
with zipfile.ZipFile(sys.argv[3]) as package:
    jar, = [n for n in package.namelist() if "/lib/instrumented-mybatis-openhelper-" in n and n.endswith(".jar")]
    (dest / Path(jar).name).write_bytes(package.read(jar))


def quote(value):
    return json.dumps(str(value)).replace("$", "\\$")


# Keep original sources untouched. Use the packaged, instrumented plugin in
# both the fixture sandbox and test classpath, ahead of Gradle's outputs.
build = (root / "build.gradle.kts").read_text()
target = 'version.set("2021.1"); type.set("IC")'
if target not in build:
    sys.exit("Baseline SDK declaration changed")
build = build.replace(target, f'instrumentCode.set(false); localPath.set({quote(sdk)})')
build += """
dependencies { testImplementation(files(%s)) }
val candidate = file(%s)
tasks.prepareTestingSandbox { pluginJar.set(candidate) }
tasks.test {
    classpath = files(candidate) + (classpath - sourceSets.main.get().output)
}
""" % (", ".join(map(quote, deps)), quote(Path(jar).name))

tests = dest / "src/test/java/org/mybatis/openhelper"
if version.startswith(("2024", "2025")):
    build += """
tasks.test {
    classpath += fileTree(intellij.localPath.get()) {
        include("lib/modules/*.jar", "plugins/java/lib/modules/*.jar")
    }
}
"""
    for file in tests.rglob("*Test.java"):
        text = file.read_text()
        # The single-argument action constructor was removed. Supply the
        # actual editor context, preserving every action and assertion.
        text = text.replace("new TestActionEvent(",
                            "new TestActionEvent(com.intellij.ide.DataManager.getInstance()"
                            ".getDataContext(myFixture.getEditor().getContentComponent()), ")
        if file.name.startswith("MultiModule"):
            point = "PsiManager psiManager = PsiManager.getInstance(getProject());"
            text = text.replace(point, "com.intellij.testFramework.IndexingTestUtil."
                                "waitUntilIndexesAreReady(getProject());\n        " + point)
        file.write_text(text)

if version.startswith("2025"):
    # Gradle IntelliJ 1.x cannot parse the non-key=value boot classpath flag.
    launches = json.loads((sdk / "product-info.json").read_text())["launch"]
    launch = next(x for x in launches if x["os"] == "macOS" and x["arch"] == "aarch64")
    args = [arg.replace("$APP_PACKAGE/Contents", str(sdk)).replace("$APP_PACKAGE", str(sdk))
            for arg in launch["additionalJvmArguments"] if not arg.startswith("-Didea.paths.selector")]
    build += """
tasks.test {
    doFirst {
        (this as Test).jvmArgumentProviders.removeIf {
            it.javaClass.name.contains("IntelliJPlatformArgumentProvider")
        }
    }
    jvmArgs(%s)
}
""" % ", ".join(map(quote, args))

if not version.startswith("2022"):
    # The old setDumb hook disappeared. Hold a real indexing task instead.
    api = "com.intellij.testFramework.DumbModeTestUtils"
    for file in (tests / "db").glob("*Test.java"):
        text = file.read_text()
        if "dumbService.setDumb(true);" not in text:
            continue
        pos = text.index("{", text.index("class " + file.stem)) + 1
        text = text[:pos] + f"\n    private {api}.EternalTaskShutdownToken dumbTask;\n" + text[pos:]
        text = text.replace("dumbService.setDumb(true);",
                            f"dumbTask = {api}.startEternalDumbModeTask(getProject());")
        text = text.replace("dumbService.setDumb(false);", "if (dumbTask != null) { "
                            + api + ".endEternalDumbModeTaskAndWaitForSmartMode(getProject(), dumbTask);"
                            " dumbTask = null; }")
        file.write_text(text)

(dest / "build.gradle.kts").write_text(build)
sys.exit(subprocess.call([gradle / "bin/gradle", "test", "--offline", "--no-daemon",
                          "--max-workers=2"], cwd=dest))
