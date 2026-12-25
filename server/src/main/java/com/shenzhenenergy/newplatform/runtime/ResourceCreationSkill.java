package com.shenzhenenergy.newplatform.runtime;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.skill.util.SkillUtil;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 默认聊天只读加载随应用打包的创建指引。 */
final class ResourceCreationSkill implements AgentSkillRepository {
    static final String TOOL = "load_skill_through_path";
    private static final String ROOT = "builtin-skills/resource-creation/";
    static final ResourceCreationSkill INSTANCE = new ResourceCreationSkill();
    private final AgentSkill skill;

    private ResourceCreationSkill() {
        try {
            var resources = new PathMatchingResourcePatternResolver();
            var guides = new LinkedHashMap<String, String>();
            for (var guide : resources.getResources("classpath:" + ROOT + "references/*.md")) {
                guides.put("references/" + guide.getFilename(), guide.getContentAsString(StandardCharsets.UTF_8));
            }
            String manifest = new ClassPathResource(ROOT + "SKILL.md").getContentAsString(StandardCharsets.UTF_8);
            skill = SkillUtil.createFrom(manifest, Map.copyOf(guides), getSource());
        } catch (IOException error) {
            throw new UncheckedIOException("无法读取内置资源创建 Skill", error);
        }
    }

    @Override public AgentSkill getSkill(String id) { return skillExists(id) ? skill : null; }
    @Override public List<String> getAllSkillNames() { return List.of(skill.getSkillId()); }
    @Override public List<AgentSkill> getAllSkills() { return List.of(skill); }
    @Override public boolean skillExists(String id) { return skill.getSkillId().equals(id); }
    @Override public AgentSkillRepositoryInfo getRepositoryInfo() { return new AgentSkillRepositoryInfo(getSource(), ROOT, false); }
    @Override public String getSource() { return "platform_builtin"; }
    @Override public boolean save(List<AgentSkill> skills, boolean force) { throw new UnsupportedOperationException("内置 Skill 只读"); }
    @Override public boolean delete(String id) { throw new UnsupportedOperationException("内置 Skill 只读"); }
    @Override public void setWriteable(boolean value) { if (value) throw new UnsupportedOperationException("内置 Skill 只读"); }
    @Override public boolean isWriteable() { return false; }
}
