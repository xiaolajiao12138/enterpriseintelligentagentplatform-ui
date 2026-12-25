package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.capabilities.SkillService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;
import org.springframework.stereotype.Service;

@Service
public final class CreationSkillActions {
    private final SkillService skills;
    private final FileService files;
    public CreationSkillActions(SkillService skills,FileService files){this.skills=skills;this.files=files;}
    public SkillService.PreparedZip prepare(Actor actor,Map<String,Object> payload) {
        String resource=UsageService.text(payload,"resourceId"),fileId=UsageService.text(payload,"fileId"),markdown=UsageService.text(payload,"skillMarkdown");
        if(fileId.isBlank()==markdown.isBlank())throw new ApiException(422,"VALIDATION_FAILED","Skill 原包与规则正文须二选一");
        byte[] zip;
        try {
            if(!fileId.isBlank()) {try(var source=files.openReadable(actor,fileId)){if(Files.size(source.path())>32*1024*1024)throw new ApiException(422,"VALIDATION_FAILED","Skill ZIP须小于32MiB");zip=Files.readAllBytes(source.path());}}
            else {
                var output=new ByteArrayOutputStream();
                try(var archive=new ZipOutputStream(output,StandardCharsets.UTF_8)){var entry=new ZipEntry("SKILL.md");entry.setTime(0);archive.putNextEntry(entry);archive.write(markdown.getBytes(StandardCharsets.UTF_8));archive.closeEntry();}
                zip=output.toByteArray();
            }
        } catch(IOException error){throw new ApiException(422,"FILE_READ_FAILED","Skill 材料读取失败");}
        return skills.prepareZip(zip,resource);
    }
    public Map<String,Object> save(Actor actor,SkillService.PreparedZip prepared) {
        var saved=skills.importPrepared(actor,prepared);var version=AgentExecution.object(saved.get("version"));
        return Map.of("targetId",saved.get("resourceId"),"targetVersionId",version.get("id"),"actualStatus","DRAFT","zipSha256",version.get("zipSha256"),"hashes",version.get("hashes"),"notice","原生 Skill 包及所属版本已保存为草稿，尚未发布。");
    }
}
