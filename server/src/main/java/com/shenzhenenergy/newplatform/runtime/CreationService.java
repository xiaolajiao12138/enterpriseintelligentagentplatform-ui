package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationData;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.ProposalRow;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.StepRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

@Service
public final class CreationService {
    private final CreationData data;
    private final RuntimeData records;
    private final RunService runs;
    private final IdentityService identity;
    private final AccessService access;
    private final AgentExecution agents;
    private final DefaultChatResources chatResources;
    private final CreationActions actions;
    private final ObjectMapper json;

    public CreationService(CreationData data, RuntimeData records, RunService runs, IdentityService identity,
                           AccessService access, AgentExecution agents, CreationActions actions, ObjectMapper json, DefaultChatResources chatResources) {
        this.data = data;
        this.records = records;
        this.runs = runs;
        this.identity = identity;
        this.access = access;
        this.agents = agents;
        this.actions = actions;
        this.json = json;
        this.chatResources = chatResources;
    }

    private ProposalRow owned(Actor actor, String id) {
        if (actor.apiKey()) throw new ApiException(403,"PERMISSION_DENIED","开放 Key 不支持创建提案");
        var proposal=data.get(id);access.requireOwner(actor,proposal.ownerPrincipalId);
        access.requireOwner(actor,records.getSession(proposal.sessionId).ownerId());
        return proposal;
    }
    private <T> T locked(ProposalRow proposal, Supplier<T> work) {
        return records.locked("runtime:session:"+proposal.sessionId,()->data.locked(proposal.id,()->records.locked("runtime:run:"+proposal.activeRunId,work)));
    }
    private Optional<ProposalRow> forRun(RecordDocument run) {
        var link=AgentExecution.object(AgentExecution.object(run.data().get("result")).get("creationLink"));
        String id=UsageService.text(link,"proposalId");
        return id.isBlank()?data.activeRun(run.id()):data.find(id);
    }
    private List<Map<String,Object>> surface(Actor actor,ProposalRow proposal){var plan=plan(proposal);return CreationSurface.messages(proposal,plan,data.json(plan.asMap()),actions.formOptions(actor,plan));}
    public Map<String,Object> get(Actor actor,String id) {var current=identity.current(actor);var proposal=owned(current,id);return locked(proposal,()->{var fresh=data.get(id);var result=visibleCreation(current,snapshot(fresh));if(!UsageService.strings(result.get("allowedActions")).isEmpty())result.put("messages",surface(current,fresh));return result;});}
    public Map<String,Object> visibleCreation(Actor actor,Map<String,Object> source) {
        var result=new LinkedHashMap<>(source);
        if(source.get("steps") instanceof List<?> steps)result.put("steps",steps.stream().map(value->{var item=new LinkedHashMap<>(AgentExecution.object(value));var step=new StepRow();step.stepStatus=UsageService.text(item,"status");step.resourceType=UsageService.text(item,"resourceType");step.targetId=UsageService.text(item,"targetId");step.documentId=UsageService.text(item,"documentId");item.put("navigation",actions.navigation(actor,step));item.put("currentProcessing",actions.processing(actor,step));return item;}).toList());
        return result;
    }
    Map<String,Object> visibleEvent(Actor actor,RecordDocument run,Map<String,Object> source) {
        var result=new LinkedHashMap<>(source);var payload=new LinkedHashMap<>(AgentExecution.object(source.get("payload")));
        if("creation.state".equals(source.get("type"))) {payload=new LinkedHashMap<>(visibleCreation(actor,payload));if(RunService.terminal(records.getRun(run.id()).data()))payload.put("allowedActions",List.of());}
        else if(payload.get("result") instanceof Map<?,?> rawResult){var content=new LinkedHashMap<>(AgentExecution.object(rawResult));if(content.get("creation") instanceof Map<?,?> creation)content.put("creation",visibleCreation(actor,AgentExecution.object(creation)));payload.put("result",content);}
        result.put("payload",payload);return result;
    }
    private CreationPlan plan(ProposalRow proposal) { return CreationPlan.parse(data.object(proposal.proposalData)); }
    private CreationPlan normalize(Actor actor,CreationPlan plan,boolean userUpdate,ProposalRow proposal) {
        Set<String> succeeded=new HashSet<>();if(proposal!=null)data.steps(proposal.id).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).forEach(step->succeeded.add(step.stepKey));
        return actions.normalize(identity.current(actor),plan,userUpdate,succeeded);
    }
    private String hash(ProposalRow proposal,CreationPlan plan) {
        return CreationProtocol.fingerprint(Map.of("plan",plan.asMap(),"saved",data.steps(proposal.id).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).map(this::receipt).toList()));
    }
    private Map<String,Object> receipt(StepRow step) {
        var result=new LinkedHashMap<String,Object>();
        result.put("stepKey",step.stepKey);result.put("operationKind",step.operationKind);result.put("resourceType",step.resourceType);result.put("status",step.stepStatus);
        result.put("businessRunId",Objects.toString(step.lastBusinessRunId,""));result.put("confirmedRevision",step.confirmedRevision);
        result.put("targetId",Objects.toString(step.targetId,""));result.put("targetVersionId",Objects.toString(step.targetVersionId,""));
        result.put("documentId",Objects.toString(step.documentId,""));result.put("jobId",Objects.toString(step.jobId,""));result.put("errorCode",Objects.toString(step.errorCode,""));
        result.put("result",data.object(step.resultData));return result;
    }
    private boolean remaining(ProposalRow proposal) {
        var saved=new HashSet<String>();data.steps(proposal.id).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).forEach(step->saved.add(step.stepKey));
        return plan(proposal).steps().stream().anyMatch(step->!saved.contains(step.stepKey()));
    }
    private Map<String,Object> snapshot(ProposalRow proposal) {
        var result=new LinkedHashMap<String,Object>();var run=records.getRun(proposal.activeRunId);
        result.put("proposalId",proposal.id);result.put("revision",proposal.revision);result.put("hash",proposal.proposalHash);result.put("phase",proposal.phase);
        result.put("rootBusinessRunId",proposal.runId);result.put("activeBusinessRunId",proposal.activeRunId);result.put("interactionId",Objects.toString(proposal.interactionId,""));
        result.put("surfaceId",proposal.surfaceId);result.put("plan",plan(proposal).asMap());
        result.put("steps",data.steps(proposal.id).stream().map(this::receipt).toList());
        result.put("allowedActions",!RunService.terminal(run.data())&&Set.of("COLLECTING","WAITING_CONFIRMATION").contains(proposal.phase)?CreationProtocol.ACTIONS:List.of());
        result.put("canContinue",RunService.terminal(run.data())&&remaining(proposal));
        result.put("notice","SCHEDULE".equals(proposal.resourceType)?"已保存的计划当前未启用，不会按计划自动执行；启用需另行确认。":"已保存项均为草稿，尚未发布；发布需到现有配置入口另行确认。");
        return result;
    }

    public Map<String,Object> propose(ExecutionScope scope,Map<String,Object> value) {
        var run=records.getRun(scope.runId());var existing=forRun(run);var normalized=normalize(scope.actor(),CreationPlan.parse(value),false,existing.orElse(null));String id=existing.map(row->row.id).orElseGet(Values::id);
        var proposal=existing.orElseGet(()->{var row=new ProposalRow();row.id=id;row.ownerPrincipalId=scope.actor().userId();row.sessionId=UsageService.text(run.data(),"sessionId");row.runId=run.id();row.activeRunId=run.id();row.surfaceId="creation-"+id;row.resourceType=normalized.resourceType();row.revision=0L;return row;});
        return locked(proposal,()->{
            if(RunService.terminal(records.getRun(run.id()).data()))throw new ApiException(409,"RUN_TERMINATED","运行已结束");
            if(existing.isPresent()&&"EXECUTING".equals(proposal.phase))throw new ApiException(409,"ACTION_CONFLICT","已确认批次不能重新规划");
            revise(proposal,normalized);
            if(existing.isEmpty())data.insert(proposal);else data.save(proposal);
            var current=records.getRun(run.id());var content=new LinkedHashMap<>(current.data());var result=new LinkedHashMap<>(AgentExecution.object(content.get("result")));
            result.putIfAbsent("creationLink",Map.of("proposalId",id,"rootBusinessRunId",proposal.runId,"previousBusinessRunId","","startActionRequestId",UsageService.text(current.data(),"clientRequestId"),"sourceRevision",0));
            content.put("result",result);records.saveRun(current.id(),current.ownerId(),current.resourceId(),content);
            return Map.of("proposalId",id,"revision",proposal.revision,"phase",proposal.phase,"missing",normalized.missing(),"notice","仅形成提案，尚未创建；必须展示预览并由用户明确确认。");
        });
    }
    private void revise(ProposalRow proposal,CreationPlan replacement) {
        if(!proposal.resourceType.equals(replacement.resourceType()))throw new ApiException(409,"ACTION_CONFLICT","资源类型变化须新建提案");
        if(proposal.proposalData!=null) {
            var previous=plan(proposal);
            if(proposal.confirmedRevision!=null&&!previous.steps().stream().map(CreationPlan.Step::stepKey).toList().equals(replacement.steps().stream().map(CreationPlan.Step::stepKey).toList()))throw new ApiException(409,"ACTION_CONFLICT","续办只能修订原未完成步骤");
            for(var saved:data.steps(proposal.id))if("SUCCEEDED".equals(saved.stepStatus)) {
                var old=previous.steps().stream().filter(step->step.stepKey().equals(saved.stepKey)).findFirst().orElseThrow();
                if(!replacement.steps().contains(old))throw new ApiException(409,"ACTION_CONFLICT","成功步骤及回执不可修改或复制");
            }
        }
        proposal.revision++;proposal.proposalData=data.json(replacement.asMap());proposal.proposalHash=hash(proposal,replacement);
        proposal.phase=replacement.missing().isEmpty()?"WAITING_CONFIRMATION":"COLLECTING";proposal.interactionId=null;
    }
    public Mono<WorkflowEngine.Outcome> execute(RecordDocument run,ExecutionScope scope) {
        var proposal=forRun(run);
        if(proposal.isPresent()&&"EXECUTING".equals(proposal.get().phase))return Mono.fromCallable(()->new WorkflowEngine.Outcome(executeBatch(scope,proposal.get().id),false));
        if(proposal.isPresent()&&proposal.get().interactionId==null&&!run.data().containsKey("startedAt")&&AgentExecution.object(AgentExecution.object(run.data().get("result")).get("creationLink")).containsKey("requestFingerprint")) {
            preview(scope.actor(),proposal.get());return Mono.just(new WorkflowEngine.Outcome(Map.of(),true));
        }
        var request=AgentExecution.object(AgentExecution.object(run.data().get("result")).get("creationRequest"));
        String input=UsageService.text(request,"pendingInput",UsageService.text(run.data(),"input"));
        var planner = new CreationPlanningTools(this, actions, access, scope);
        BiConsumer<String, Map<String, Object>> events = (type, payload) -> runs.emit(run.id(), type, payload);
        var tools = new ArrayList<>(planner.tools());
        tools.addAll(chatResources.tools(scope, events));
        return agents.executeCreation(scope, UsageService.text(run.data(), "sessionId"), input,
                        UsageService.strings(run.data().get("attachmentIds")), tools,
                        planner.instructions(AgentExecution.object(request.get("context"))), events)
                .map(result->{var current=forRun(records.getRun(run.id()));if(current.isEmpty())return new WorkflowEngine.Outcome(result,false);preview(scope.actor(),current.get());return new WorkflowEngine.Outcome(result,true);});
    }
    private void preview(Actor actor,ProposalRow proposal) {
        locked(proposal,()->{
            var current=data.get(proposal.id);if(current.interactionId!=null)return null;
            String id=Values.id();current.interactionId=id;
            var interaction=new LinkedHashMap<String,Object>();interaction.put("id",id);interaction.put("interactionId",id);interaction.put("runId",current.activeRunId);
            interaction.put("creationProposalId",current.id);interaction.put("creationRevision",current.revision);
            interaction.put("nodeId","creation:"+current.id+":r"+current.revision);interaction.put("status","WAITING");interaction.put("prompt","请补充、更新预览或明确确认保存");
            interaction.put("createdAt",Instant.now().toString());interaction.put("formSchema",Map.of("proposalId",current.id,"revision",current.revision,"hash",current.proposalHash,"businessRunId",current.activeRunId,"plan",plan(current).asMap()));
            records.createInteraction(id,actor.userId(),current.activeRunId,interaction);data.save(current);
            var run=records.getRun(current.activeRunId);var state=new LinkedHashMap<>(run.data());state.put("waitingInteractions",List.of(id));records.saveRun(run.id(),run.ownerId(),run.resourceId(),state);
            runs.emit(run.id(),"creation.state",snapshot(current));
            runs.emit(run.id(),"creation.a2ui",Map.of("messages",surface(actor,current)));
            runs.emit(run.id(),"interaction.required",Map.of("interactionId",id,"proposalId",current.id,"revision",current.revision,"phase",current.phase,"businessStatus","WAITING_INPUT"));
            return null;
        });
    }
    public boolean readyToResume(String runId) {
        var proposal=data.activeRun(runId);
        if(proposal.isEmpty())return false;
        if("EXECUTING".equals(proposal.get().phase))return true;
        return proposal.get().interactionId!=null&&"RESPONDED".equals(records.getInteraction(proposal.get().interactionId).data().get("status"));
    }

    public Map<String,Object> action(Actor actor,String proposalId,Map<String,Object> body) {
        owned(actor,proposalId);
        String interactionId=UsageService.text(body,"interactionId");
        var interaction=records.getInteraction(interactionId);
        if(!UsageService.text(interaction.data(),"nodeId").startsWith("creation:"+proposalId+":r"))throw new ApiException(409,"PROPOSAL_STALE","交互不属于当前提案");
        return respond(actor,interactionId,body,UsageService.text(body,"clientRequestId"));
    }
    public Map<String,Object> respond(Actor actor,String interactionId,Object response,String requestId) {
        var body=new LinkedHashMap<>(AgentExecution.object(response));
        if(requestId==null||requestId.isBlank()||!requestId.equals(body.get("clientRequestId"))||!interactionId.equals(body.get("interactionId"))
                ||!Set.of("interactionId","proposalRevision","proposalHash","clientRequestId","message").equals(body.keySet()))throw new ApiException(422,"ACTION_INVALID","创建动作信封无效");
        var interaction=records.getInteraction(interactionId);access.requireOwner(actor,interaction.ownerId());
        String node=UsageService.text(interaction.data(),"nodeId");int revisionMarker=node.lastIndexOf(":r");
        if(!node.startsWith("creation:")||revisionMarker<9)throw new ApiException(422,"ACTION_INVALID","不是创建交互");
        String proposalId=node.substring(9,revisionMarker);var proposal=owned(actor,proposalId);
        var message=AgentExecution.object(body.get("message"));CreationProtocol.action(message);
        if(message.containsKey("error"))return Map.of("reported",true,"proposalId",proposalId);
        var action=AgentExecution.object(message.get("userAction"));String name=UsageService.text(action,"name");
        var context=AgentExecution.object(action.get("context"));String fingerprint=CreationProtocol.fingerprint(body);
        AtomicBoolean resume=new AtomicBoolean(),cancel=new AtomicBoolean();
        var accepted=locked(proposal,()->{
            var original=records.getInteraction(interactionId);var saved=AgentExecution.object(original.data().get("response"));
            if("RESPONDED".equals(original.data().get("status"))) {
                if(requestId.equals(original.data().get("clientRequestId"))&&fingerprint.equals(saved.get("fingerprint")))return AgentExecution.object(saved.get("accepted"));
                throw new ApiException(409,"ACTION_CONFLICT","旧交互已处理，不能再次授权");
            }
            if(data.usedActionKey(proposalId,requestId))throw new ApiException(409,"ACTION_CONFLICT","动作键已用于另一修订或交互");
            var current=data.get(proposalId);var run=records.getRun(current.activeRunId);
            if(RunService.terminal(run.data())||!original.resourceId().equals(current.activeRunId))throw new ApiException(409,"RUN_TERMINATED","旧 Run 只能只读，续办须重新预览");
            if(!"WAITING_INPUT".equals(run.data().get("status"))||!interactionId.equals(current.interactionId)||UsageService.num(body,"proposalRevision",-1)!=current.revision||!current.proposalHash.equals(body.get("proposalHash"))
                    ||!current.surfaceId.equals(action.get("surfaceId"))||!name.equals(action.get("sourceComponentId"))||!current.id.equals(context.get("proposalId"))
                    ||UsageService.num(context,"revision",-1)!=current.revision||!current.proposalHash.equals(context.get("hash")))throw new ApiException(409,"PROPOSAL_STALE","预览已变化，请读取当前提案");
            if(!Set.of("COLLECTING","WAITING_CONFIRMATION").contains(current.phase))throw new ApiException(409,"ACTION_CONFLICT","当前阶段不接受编辑或确认");
            var result=Map.<String,Object>of("interactionId",interactionId,"proposalId",proposalId,"businessRunId",current.activeRunId,"confirmedRevision",current.revision,"status","ACCEPTED");
            var state=new LinkedHashMap<>(run.data());
            if("update_proposal".equals(name)) {
                CreationPlan replacement=editFields(parsePlanJson(UsageService.text(context,"planJson")),plan(current),AgentExecution.object(context.get("fields")),context);
                revise(current,normalize(actor,replacement,true,current));
            } else if("confirm_create".equals(name)) {
                var checked=normalize(actor,plan(current),true,current);
                if(!checked.missing().isEmpty()||!plan(current).missing().isEmpty())throw new ApiException(422,"CREATION_INCOMPLETE","请补齐缺项并更新预览后再确认");
                if(!CreationProtocol.fingerprint(checked.asMap()).equals(CreationProtocol.fingerprint(plan(current).asMap())))throw new ApiException(409,"PROPOSAL_STALE","当前依赖或配置已变化，请更新预览并重新确认");
                current.phase="EXECUTING";current.confirmedRevision=current.revision;current.confirmationRequestId=requestId;
                freezeSteps(current);state.put("status","QUEUED");state.put("waitingInteractions",List.of());resume.set(true);
            } else if("clarify".equals(name)) {
                String text=UsageService.text(context,"text").trim();if(text.isEmpty())throw new ApiException(422,"VALIDATION_FAILED","请填写补充说明");
                var resultData=new LinkedHashMap<>(AgentExecution.object(state.get("result")));var request=new LinkedHashMap<>(AgentExecution.object(resultData.get("creationRequest")));request.put("pendingInput",text);resultData.put("creationRequest",request);state.put("result",resultData);
                current.interactionId=null;current.revision++;current.proposalHash=hash(current,plan(current));
                state.put("status","QUEUED");state.put("waitingInteractions",List.of());resume.set(true);
            } else if("cancel_proposal".equals(name))cancel.set(true);
            var responseData=new LinkedHashMap<>(original.data());responseData.put("response",Map.of("fingerprint",fingerprint,"accepted",result));responseData.put("clientRequestId",requestId);responseData.put("status","RESPONDED");responseData.put("respondedAt",Instant.now().toString());
            records.saveInteraction(interactionId,actor.userId(),original.resourceId(),responseData);data.save(current);records.saveRun(run.id(),run.ownerId(),run.resourceId(),state);
            runs.emit(run.id(),"interaction.responded",Map.of("interactionId",interactionId,"proposalId",proposalId,"action",name));
            if("update_proposal".equals(name))preview(actor,current);
            return result;
        });
        if(cancel.get())runs.cancel(actor,proposal.activeRunId);else if(resume.get())runs.resumeCreation(proposal.activeRunId);
        return accepted;
    }
    private CreationPlan parsePlanJson(String value) {
        try { return CreationPlan.parse(json.readValue(value,new TypeReference<Map<String,Object>>(){})); }
        catch(java.io.IOException error){throw new ApiException(422,"CREATION_PLAN_INVALID","配置必须是合法 JSON 对象");}
    }
    private CreationPlan editFields(CreationPlan replacement,CreationPlan source,Map<String,Object> fields,Map<String,Object> context) {
        var originals=new HashMap<String,CreationPlan.Step>();source.steps().forEach(step->originals.put(step.stepKey(),step));
        var allowed=new HashSet<String>();source.steps().forEach(step->List.of("name","emptyKnowledge","shareConfirmed","at","timeZone").forEach(key->allowed.add(step.stepKey()+"_"+key)));
        if(!allowed.containsAll(fields.keySet()))throw new ApiException(422,"ACTION_INVALID","表单包含未知字段");
        var steps=replacement.steps().stream().map(step->{
            var payload=new LinkedHashMap<>(step.payload());var old=originals.get(step.stepKey());var edits=new LinkedHashMap<String,Object>();
            for(String key:List.of("name","emptyKnowledge","shareConfirmed","at","timeZone"))if(fields.containsKey(step.stepKey()+"_"+key))edits.put(key,fields.get(step.stepKey()+"_"+key));
            if(context.containsKey("files_"+step.stepKey()))edits.put("fileIds",context.get("files_"+step.stepKey()));
            for(var entry:edits.entrySet()) {
                String key=entry.getKey();Object value=entry.getValue();
                if("fileIds".equals(key)) {
                    List<String> ids=value instanceof Map<?,?> map?map.values().stream().map(Object::toString).toList():UsageService.strings(value);
                    if(ids.size()>1)throw new ApiException(422,"ACTION_INVALID","每个入库步骤选择一个文件；多个材料请增加独立步骤");
                    String file=ids.isEmpty()?"":ids.getFirst();if(old==null||!file.equals(UsageService.text(old.payload(),"fileId")))payload.put("fileId",file);
                } else if(old==null||!Objects.equals(value,old.payload().getOrDefault(key,Set.of("emptyKnowledge","shareConfirmed").contains(key)?false:"")))payload.put(key,value);
            }
            for(String field:List.of("ownerOrgId","modelId","embeddingModelId","kind","resourceId")) {
                String key="select_"+step.stepKey()+"_"+field;if(!context.containsKey(key))continue;
                Object value=context.get(key);List<String> values=value instanceof Map<?,?> map?map.values().stream().map(Object::toString).toList():UsageService.strings(value);if(values.size()>1)throw new ApiException(422,"ACTION_INVALID","候选字段只能单选");String selected=values.isEmpty()?"":values.getFirst();
                boolean configField=Set.of("modelId","embeddingModelId").contains(field)||("kind".equals(field)&&"TOOL".equals(step.resourceType()));
                Map<String,Object> previous=old==null?Map.of():configField?AgentExecution.object(old.payload().get("config")):old.payload();
                if(!selected.equals(UsageService.text(previous,field))){if(configField){var config=new LinkedHashMap<>(AgentExecution.object(payload.get("config")));config.put(field,selected);payload.put("config",config);}else payload.put(field,selected);}
            }
            return new CreationPlan.Step(step.stepKey(),step.operationKind(),step.resourceType(),payload,step.dependsOn());
        }).toList();
        return new CreationPlan(replacement.resourceType(),steps,replacement.missing(),replacement.sources());
    }
    private void freezeSteps(ProposalRow proposal) {
        var existing=new HashMap<String,StepRow>();data.steps(proposal.id).forEach(step->existing.put(step.stepKey,step));
        for(var spec:plan(proposal).steps()) {
            var step=existing.get(spec.stepKey());if(step!=null&&"SUCCEEDED".equals(step.stepStatus))continue;
            boolean fresh=step==null;if(fresh){step=new StepRow();step.id=Values.id();step.proposalId=proposal.id;step.stepKey=spec.stepKey();step.operationKind=spec.operationKind();step.resourceType=spec.resourceType();}
            if(!step.operationKind.equals(spec.operationKind())||!step.resourceType.equals(spec.resourceType()))throw new ApiException(409,"ACTION_CONFLICT","原步骤操作或类型不可变");
            step.confirmedRevision=proposal.revision;step.payloadHash=CreationProtocol.fingerprint(spec.payload());step.lastBusinessRunId=proposal.activeRunId;step.stepStatus="PLANNED";step.errorCode=null;step.resultData="{}";
            if(fresh)data.insertStep(step);else data.saveStep(step);
        }
    }

    public Map<String,Object> continuation(Actor actor,String id,Map<String,Object> request) {
        var proposal=owned(actor,id);
        if(!Set.of("sourceBusinessRunId","proposalRevision","proposalHash","clientRequestId","action").equals(request.keySet())||!"continue_remaining".equals(request.get("action"))||UsageService.text(request,"clientRequestId").isBlank())throw new ApiException(422,"ACTION_INVALID","续办请求无效");
        String key=UsageService.text(request,"clientRequestId"),fingerprint=CreationProtocol.fingerprint(request);AtomicBoolean created=new AtomicBoolean();
        var accepted=records.locked("runtime:session:"+proposal.sessionId,()->data.locked(id,()->{
            var existing=records.findRunByClientRequest(proposal.sessionId,key);
            if(existing.isPresent()) {
                var link=AgentExecution.object(AgentExecution.object(existing.get().data().get("result")).get("creationLink"));
                if(!CreationProtocol.MODE.equals(existing.get().data().get("executionMode"))||!id.equals(link.get("proposalId"))||!fingerprint.equals(link.get("requestFingerprint")))throw new ApiException(409,"ACTION_CONFLICT","续办请求键已用于不同内容");
                return continuationReceipt(existing.get(),link);
            }
            var current=data.get(id);var source=records.getRun(current.activeRunId);
            if(!current.activeRunId.equals(request.get("sourceBusinessRunId"))||current.revision!=UsageService.num(request,"proposalRevision",-1)||!current.proposalHash.equals(request.get("proposalHash")))throw new ApiException(409,"CONTINUATION_STALE","源预览已被续办，请读取当前提案");
            if(!RunService.terminal(source.data()))throw new ApiException(409,"RUN_NOT_TERMINAL","等待中的原 Run 应响应当前交互");
            if(!remaining(current))throw new ApiException(409,"NO_REMAINING_STEPS","没有可续办步骤");
            var link=Map.<String,Object>of("proposalId",id,"rootBusinessRunId",current.runId,"previousBusinessRunId",source.id(),"startActionRequestId",key,"sourceRevision",current.revision,"requestFingerprint",fingerprint);
            var next=runs.createContinuation(identity.current(actor),source,key,link);current.activeRunId=UsageService.text(next,"id");revise(current,normalize(actor,plan(current),true,current));data.save(current);created.set(true);
            return continuationReceipt(records.getRun(current.activeRunId),link);
        }));
        if(created.get())runs.enqueueCreation(UsageService.text(accepted,"businessRunId"));return accepted;
    }
    private Map<String,Object> continuationReceipt(RecordDocument run,Map<String,Object> link) {
        return Map.of("proposalId",link.get("proposalId"),"rootBusinessRunId",link.get("rootBusinessRunId"),"previousBusinessRunId",link.get("previousBusinessRunId"),"businessRunId",run.id(),"runId",UsageService.text(run.data(),"clientRequestId"),"status",run.data().get("status"));
    }
    private Map<String,Object> executeBatch(ExecutionScope scope,String id) {
        var proposal=data.get(id);var plan=plan(proposal);var completed=new LinkedHashMap<String,Map<String,Object>>();
        data.steps(id).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).forEach(step->completed.put(step.stepKey,data.object(step.resultData)));
        for(var spec:plan.steps()) {
            if(completed.containsKey(spec.stepKey()))continue;
            try {
                if(Boolean.TRUE.equals(records.getRun(scope.runId()).data().get("cancelRequested")))throw new CancellationException();
                Actor current=identity.current(scope.actor());var commit=actions.prepare(current,spec,completed);
                var result=locked(proposal,()->{
                    var row=data.get(id);var run=records.getRun(scope.runId());
                    if(RunService.terminal(run.data())||Boolean.TRUE.equals(run.data().get("cancelRequested")))throw new CancellationException();
                    if(!"EXECUTING".equals(row.phase)||!scope.runId().equals(row.activeRunId)||!Objects.equals(row.confirmedRevision,proposal.confirmedRevision))throw new ApiException(409,"PROPOSAL_STALE","批次确认已变化");
                    var step=data.steps(id).stream().filter(item->item.stepKey.equals(spec.stepKey())).findFirst().orElseThrow();
                    if("SUCCEEDED".equals(step.stepStatus))return data.object(step.resultData);
                    var saved=commit.get();step.stepStatus="SUCCEEDED";step.resultData=data.json(saved);step.targetId=UsageService.text(saved,"targetId",UsageService.text(saved,"id"));step.targetVersionId=UsageService.text(saved,"targetVersionId");step.documentId=UsageService.text(saved,"documentId");step.jobId=UsageService.text(saved,"jobId");data.saveStep(step);return saved;
                });
                completed.put(spec.stepKey(),result);runs.emit(scope.runId(),"creation.progress",Map.of("stepKey",spec.stepKey(),"result",result));
            } catch(CancellationException cancelled){throw cancelled;}
            catch(RuntimeException failure) {
                String code=failure instanceof ApiException api?api.code():"CREATION_STEP_FAILED";
                locked(proposal,()->{var step=data.steps(id).stream().filter(item->item.stepKey.equals(spec.stepKey())).findFirst().orElseThrow();if(!"SUCCEEDED".equals(step.stepStatus)){step.stepStatus="FAILED";step.errorCode=code;step.resultData=data.json(Map.of("errorCode",code,"message",failure instanceof ApiException?failure.getMessage():"保存失败，请核对当前权限和输入"));data.saveStep(step);}return null;});
                if(completed.isEmpty())throw failure;break;
            }
        }
        var current=data.get(id);String phase=remaining(current)?"PARTIAL":"COMPLETED";
        var result=snapshot(current);result.put("phase",phase);
        return Map.of("creation",result,"text",phase.equals("PARTIAL")?"本批次部分完成；已保存项未发布/未启用。请核对回执后重新预览剩余项。":"已保存真实草稿，尚未发布；自动化保持未启用，不会自动执行。请按当前权限到配置入口后续操作。");
    }
    public <T> T finishLocked(String runId,Supplier<T> work) {
        var proposal=forRun(records.getRun(runId));return proposal.isPresent()?locked(proposal.get(),work):work.get();
    }
    public Map<String,Object> freeze(RecordDocument run,String status,Map<String,Object> result,String error) {
        var optional=forRun(run);if(optional.isEmpty())return result;var proposal=data.get(optional.get().id);
        if(!run.id().equals(proposal.activeRunId))return result;
        proposal.phase=switch(status){case "CANCELLED"->"CANCELLED";case "INTERRUPTED"->"INTERRUPTED";case "COMPLETED"->remaining(proposal)?"PARTIAL":"COMPLETED";default->data.steps(proposal.id).stream().anyMatch(step->"SUCCEEDED".equals(step.stepStatus))?"PARTIAL":"FAILED";};
        data.save(proposal);var view=snapshot(proposal);view.put("allowedActions",List.of());view.put("canContinue",remaining(proposal));var output=new LinkedHashMap<>(result);output.put("creation",view);return output;
    }
}
