#!/usr/bin/env python3
"""读取主代理解析的真实依赖，核验能力模块使用的原生API签名。"""
from pathlib import Path
import subprocess


def main():
    """仅调用javap，不构建共享target，不编译其他代理的源码。"""
    root = Path(__file__).resolve().parents[2]
    classpath = (root / 'evidence/environment/dependencies.classpath').read_text().strip()
    classes = ['io.agentscope.core.skill.AgentSkill', 'io.agentscope.core.skill.util.SkillUtil',
               'io.agentscope.core.tool.mcp.McpClientBuilder',
               'org.springframework.ai.openai.OpenAiEmbeddingOptions$Builder',
               'org.springframework.ai.openai.OpenAiEmbeddingModel$Builder',
               'org.springframework.ai.embedding.Embedding', 'com.openai.client.OpenAIClient',
               'org.springframework.ai.openai.setup.OpenAiSetup']
    output = []
    for name in classes:
        result = subprocess.run(['/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin/javap', '-classpath', classpath, name], capture_output=True, text=True, check=True)
        output.append('CLASS ' + name + ' EXIT ' + str(result.returncode) + '\n' + result.stdout + result.stderr)
    (root / 'evidence/capabilities/library-signatures.txt').write_text('\n'.join(output))
    print('CAPABILITY_API_SIGNATURES_PASSED: classes=' + str(len(classes)))


if __name__ == '__main__':
    main()
