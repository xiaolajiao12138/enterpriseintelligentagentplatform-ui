#!/usr/bin/env python3
"""用JShell运行FileService原方法验证真实目录边界，不新增Java测试类或运行Maven。"""
from pathlib import Path
import hashlib
import json
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
SOURCE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge/FileService.java'
OUTPUT = ROOT / 'runtime/fixtures/knowledge'
EVIDENCE = ROOT / 'evidence/acceptance/knowledge'
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-17.0.12/Contents/Home')


def extract_method(source, signature):
    """提取当前源码中的原始方法，验证对象与交付实现保持一致。"""
    start = source.index(signature)
    opened = source.index('{', start)
    depth = 1
    offset = opened + 1
    while depth:
        if source[offset] == '{':
            depth += 1
        elif source[offset] == '}':
            depth -= 1
        offset += 1
    return source[start:offset]


def main():
    """所有场景只读写本验证专属临时目录，保留执行证据和源码摘要。"""
    source = SOURCE.read_text()
    cleanup = extract_method(source, 'public void cleanupWorkingDirectory(String runId)')
    safe_id = extract_method(source, 'private void safeId(String id)').replace('private void', 'void', 1)
    OUTPUT.mkdir(parents=True, exist_ok=True)
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    temporary = Path(tempfile.mkdtemp(prefix='workspace-cleanup-', dir=OUTPUT))
    script = '''import java.nio.file.*;
import java.io.*;
class ApiException extends RuntimeException { ApiException(int status, String code, String message) { super(code + ":" + message); } }
Path root = Path.of(ROOT_PATH);
SAFE_ID_METHOD
CLEANUP_METHOD
void verify(String name, boolean passed) { if (!passed) throw new AssertionError(name); System.out.println("PASS " + name); }
{
    Files.createDirectories(root.resolve("files"));
    Path artifact = Files.writeString(root.resolve("files/artifact"), "persistent");
    Path other = Files.createDirectories(root.resolve("workspaces/other-run"));
    Path otherFile = Files.writeString(other.resolve("keep"), "other");
    Path run = Files.createDirectories(root.resolve("workspaces/target-run/nested"));
    Files.writeString(run.resolve("temporary"), "temporary");
    Path external = Files.createDirectories(root.resolve("outside"));
    Path sentinel = Files.writeString(external.resolve("keep"), "external");
    Files.createSymbolicLink(run.resolve("external-directory"), external);
    Files.createSymbolicLink(run.resolve("external-file"), sentinel);
    Files.createSymbolicLink(run.resolve("dangling"), external.resolve("missing"));
    cleanupWorkingDirectory("target-run");
    verify("nested-run-removed", !Files.exists(root.resolve("workspaces/target-run"), LinkOption.NOFOLLOW_LINKS));
    verify("external-link-targets-preserved", Files.readString(sentinel).equals("external"));
    verify("persistent-artifacts-preserved", Files.readString(artifact).equals("persistent"));
    verify("other-run-preserved", Files.readString(otherFile).equals("other"));
    cleanupWorkingDirectory("target-run");
    cleanupWorkingDirectory("never-created");
    verify("missing-run-does-not-create", !Files.exists(root.resolve("workspaces/never-created")));
    boolean traversalRejected = false;
    try { cleanupWorkingDirectory("../outside"); } catch (ApiException expected) { traversalRejected = true; }
    verify("path-traversal-rejected", traversalRejected && Files.exists(sentinel));
    Files.createSymbolicLink(root.resolve("workspaces/linked-run"), external);
    boolean runLinkRejected = false;
    try { cleanupWorkingDirectory("linked-run"); } catch (ApiException expected) { runLinkRejected = true; }
    verify("run-directory-link-rejected", runLinkRejected && Files.isSymbolicLink(root.resolve("workspaces/linked-run")) && Files.exists(sentinel));
    Path regular = Files.writeString(root.resolve("workspaces/regular-file"), "keep");
    boolean regularRejected = false;
    try { cleanupWorkingDirectory("regular-file"); } catch (ApiException expected) { regularRejected = true; }
    verify("non-directory-target-rejected", regularRejected && Files.readString(regular).equals("keep"));
    Path concurrent = Files.createDirectories(root.resolve("workspaces/concurrent-run"));
    for (int index = 0; index < 100; index++) Files.writeString(Files.createDirectories(concurrent.resolve("dir-" + index)).resolve("file"), "temporary");
    java.util.List<Throwable> failures = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    java.util.List<Thread> cleaners = new java.util.ArrayList<>();
    for (int index = 0; index < 8; index++) cleaners.add(new Thread(() -> { try { cleanupWorkingDirectory("concurrent-run"); } catch (Throwable failure) { failures.add(failure); } }));
    cleaners.forEach(Thread::start);
    for (Thread cleaner : cleaners) cleaner.join();
    verify("concurrent-cleanup-idempotent", failures.isEmpty() && !Files.exists(concurrent, LinkOption.NOFOLLOW_LINKS));
    Path actualRoot = root;
    root = actualRoot.resolve("linked-parent-case");
    Files.createDirectories(root);
    Files.createSymbolicLink(root.resolve("workspaces"), actualRoot.resolve("workspaces"));
    boolean parentLinkRejected = false;
    try { cleanupWorkingDirectory("other-run"); } catch (ApiException expected) { parentLinkRejected = true; }
    verify("workspace-parent-link-rejected", parentLinkRejected && Files.exists(otherFile));
    Path linkedRoot = actualRoot.resolve("root-link");
    Files.createSymbolicLink(linkedRoot, actualRoot);
    root = linkedRoot;
    boolean rootLinkRejected = false;
    try { cleanupWorkingDirectory("other-run"); } catch (ApiException expected) { rootLinkRejected = true; }
    verify("runtime-root-link-rejected", rootLinkRejected && Files.exists(otherFile));
    System.out.println("WORKSPACE_CLEANUP_PASSED checks=11");
}
/exit
'''.replace('ROOT_PATH', json.dumps(str(temporary / 'runtime'))).replace('SAFE_ID_METHOD', safe_id).replace('CLEANUP_METHOD', cleanup)
    snippet = temporary / 'cleanup.jsh'
    snippet.write_text(script)
    env = dict(os.environ)
    env['JAVA_HOME'] = str(JDK)
    command = [str(JDK / 'bin/jshell'), '--execution', 'local', '--feedback', 'concise',
               '-J-Djava.util.prefs.userRoot=' + str(temporary / 'preferences'), str(snippet)]
    result = subprocess.run(command, cwd=ROOT, env=env, text=True, capture_output=True, timeout=60)
    output = result.stdout + result.stderr
    (EVIDENCE / 'workspace-cleanup.log').write_text(output)
    print(output, end='')
    passed = result.returncode == 0 and output.count('PASS ') == 11 and 'WORKSPACE_CLEANUP_PASSED checks=11' in output
    passed = passed and '|  Error:' not in output and 'Exception ' not in output
    report = {'sourceSha256': hashlib.sha256(SOURCE.read_bytes()).hexdigest(), 'command': command,
              'exitCode': result.returncode, 'checks': output.count('PASS '), 'passed': passed,
              'scope': 'JShell执行从当前FileService提取的cleanupWorkingDirectory及safeId；不验证Spring注入或RunService调用'}
    (EVIDENCE / 'workspace-cleanup.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    assert passed, 'JShell目录边界检查未取得完整成功证据'
    print('WORKSPACE_CLEANUP_WRAPPER_PASSED')


if __name__ == '__main__':
    main()
