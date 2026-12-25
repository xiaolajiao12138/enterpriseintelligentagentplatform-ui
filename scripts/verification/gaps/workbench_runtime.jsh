import java.util.*;
import java.lang.reflect.*;
import com.shenzhenenergy.newplatform.runtime.*;
import com.shenzhenenergy.newplatform.core.*;
import io.agentscope.core.model.*;
import io.agentscope.core.message.*;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
int passed=0;
int failed=0;
void check(String name,boolean value){if(value){passed++;System.out.println("PASS "+name);}else{failed++;System.out.println("FAIL "+name);}}
{
    var schema=Map.<String,Object>of("type","object","properties",Map.of("topic",Map.of("type","string"),"count",Map.of("type","integer","minimum",1)),"required",List.of("topic"),"additionalProperties",false);
    var config=Map.<String,Object>of("inputSchema",schema);
    var input=PromptTemplate.input("{\"topic\":\"经营月报\",\"count\":2}",config);
    check("input-schema-preserves-object",input instanceof Map<?,?> && ((Map<?,?>)input).get("count") instanceof Number);
    boolean rejected=false;try{PromptTemplate.input("{\"count\":2}",config);}catch(ApiException expected){rejected="VALIDATION_FAILED".equals(expected.code());}
    check("input-required-rejected",rejected);
    rejected=false;try{PromptTemplate.input("{\"topic\":\"月报\",\"unknown\":true}",config);}catch(ApiException expected){rejected="VALIDATION_FAILED".equals(expected.code());}
    check("input-unknown-rejected-only-when-configured",rejected);
    check("no-schema-retains-free-text","自由输入".equals(PromptTemplate.input("自由输入",Map.of())));
    check("string-schema-retains-free-text","自由输入".equals(PromptTemplate.input("自由输入",Map.of("inputSchema",Map.of("type","string")))));
    var defaults=Map.<String,Object>of("region","华南","topic","默认主题");
    check("template-defaults-and-explicit-input","华南|经营月报|经营月报".equals(PromptTemplate.render("{{region}}|{{topic}}|{{input.topic}}",input,defaults)));
    check("template-whole-input-is-json",PromptTemplate.render("{{input}}",input,defaults).contains("经营月报"));
    check("template-unknown-is-empty","AB".equals(PromptTemplate.render("A{{missing}}B",input,defaults)));
    check("template-does-not-evaluate-code","{{7*7}}".equals(PromptTemplate.render("{{7*7}}",input,defaults)));
    check("template-does-not-expand-user-placeholders","{{region}}".equals(PromptTemplate.render("{{topic}}",Map.of("topic","{{region}}"),defaults)));
    check("input-explicit-empty-overrides-default","".equals(PromptTemplate.render("{{topic}}",Map.of("topic",""),defaults)));
    check("input-default-object-unmodified","默认主题".equals(defaults.get("topic")));
    check("effort-omitted-preserves-provider-default",PromptTemplate.reasoningEffort(Map.of(),Map.of())==null);
    check("effort-explicit-provider-support","high".equals(PromptTemplate.reasoningEffort(Map.of("reasoningEffort","high"),Map.of("supportedReasoningEfforts",List.of("low","medium","high")))));
    rejected=false;try{PromptTemplate.reasoningEffort(Map.of("reasoningEffort","high"),Map.of("model","gpt-5"));}catch(ApiException expected){rejected="CAPABILITY_NOT_SUPPORTED".equals(expected.code());}
    check("model-name-does-not-invent-effort-support",rejected);
    rejected=false;try{PromptTemplate.reasoningEffort(Map.of("reasoningEffort","ultra"),Map.of("supportedReasoningEfforts",List.of("ultra")));}catch(ApiException expected){rejected="VALIDATION_FAILED".equals(expected.code());}
    check("unsupported-native-effort-rejected",rejected);
    var request=new OpenAIRequest();new OpenAIChatFormatter().applyOptions(request,GenerateOptions.builder().reasoningEffort("high").build(),GenerateOptions.builder().build());
    check("native-effort-mapped-to-http-field","high".equals(request.getReasoningEffort())&&JsonUtils.getJsonCodec().toJson(request).contains("\"reasoning_effort\":\"high\""));
    var engine=new WorkflowEngine(null,null,null,null);
    var variables=WorkflowEngine.class.getDeclaredMethod("variables",Object.class,Map.class,Map.class);variables.setAccessible(true);
    var resolve=WorkflowEngine.class.getDeclaredMethod("resolve",Object.class,Map.class);resolve.setAccessible(true);
    var context=Map.<String,Object>of("region","华南","count",3);
    var vars=(Map<String,Object>)variables.invoke(engine,Map.of("topic","月报"),Map.of(),context);
    check("workflow-context-string-resolves","区域：华南".equals(resolve.invoke(engine,"区域：${context.region}",vars)));
    check("workflow-context-retains-number",Integer.valueOf(3).equals(resolve.invoke(engine,"${context.count}",vars)));
    check("workflow-input-remains-addressable","月报".equals(resolve.invoke(engine,"${input.topic}",vars)));
    rejected=false;try{resolve.invoke(engine,"${context.missing}",vars);}catch(InvocationTargetException expected){rejected=expected.getCause() instanceof ApiException;}
    check("workflow-unknown-context-explicit-error",rejected);
    var legacy=(Map<String,Object>)variables.invoke(engine,Map.of("text","原输入"),Map.of("context",Map.of("output","旧节点输出")),Map.of());
    check("legacy-context-node-short-reference-retained","旧节点输出".equals(resolve.invoke(engine,"${context.output}",legacy)));
    check("legacy-context-node-explicit-reference-retained","旧节点输出".equals(resolve.invoke(engine,"${nodes.context.output}",legacy)));
    var output=AgentExecution.class.getDeclaredMethod("structuredOutput",String.class,Map.class);output.setAccessible(true);
    var outputSchema=Map.<String,Object>of("type","object","properties",Map.of("count",Map.of("type","integer")),"required",List.of("count"));
    check("structured-model-output-retains-object",output.invoke(null,"{\"count\":2}",outputSchema) instanceof Map<?,?>);
    rejected=false;try{output.invoke(null,"{\"count\":\"wrong\"}",outputSchema);}catch(InvocationTargetException expected){rejected=expected.getCause() instanceof ApiException api&&"MODEL_OUTPUT_INVALID".equals(api.code())&&api.getMessage().contains("output.count");}
    check("model-output-schema-error-keeps-code-and-field",rejected);
    rejected=false;try{output.invoke(null,"invalid-json",outputSchema);}catch(InvocationTargetException expected){rejected=expected.getCause() instanceof ApiException api&&"MODEL_OUTPUT_INVALID".equals(api.code());}
    check("model-output-json-error-keeps-model-code",rejected);
    var outputPrompt=AgentExecution.class.getDeclaredMethod("outputPrompt",String.class,Map.class);outputPrompt.setAccessible(true);
    var outputResult=AgentExecution.class.getDeclaredMethod("outputResult",Msg.class,Map.class);outputResult.setAccessible(true);
    var object=AgentExecution.class.getDeclaredMethod("object",Object.class);object.setAccessible(true);
    var omitted=(Map<String,Object>)object.invoke(null,(Object)null);
    var plain=Msg.builder().id("plain-message").role(MsgRole.ASSISTANT).content(TextBlock.builder().text("普通文本回复").build()).build();
    check("omitted-output-schema-does-not-add-json-prompt","普通提示".equals(outputPrompt.invoke(null,"普通提示",omitted)));
    check("empty-output-schema-does-not-add-json-prompt","普通提示".equals(outputPrompt.invoke(null,"普通提示",Map.of())));
    var omittedResult=(Map<String,Object>)outputResult.invoke(null,plain,omitted);
    check("omitted-output-schema-retains-plain-text","普通文本回复".equals(omittedResult.get("text"))&&"plain-message".equals(omittedResult.get("messageId"))&&!omittedResult.containsKey("data"));
    var emptyResult=(Map<String,Object>)outputResult.invoke(null,plain,Map.of());
    check("empty-output-schema-retains-plain-input-and-response","普通文本任务".equals(PromptTemplate.input("普通文本任务",Map.of("outputSchema",Map.of())))&&"普通文本回复".equals(emptyResult.get("text"))&&!emptyResult.containsKey("data"));
    check("nonempty-output-schema-adds-json-prompt",outputPrompt.invoke(null,"普通提示",outputSchema).toString().contains("请严格输出符合以下JSON Schema的JSON："));
    var structured=Msg.builder().role(MsgRole.ASSISTANT).content(TextBlock.builder().text("{\"count\":2}").build()).build();
    var structuredResult=(Map<String,Object>)outputResult.invoke(null,structured,outputSchema);
    check("nonempty-output-schema-still-parses-result",structuredResult.get("data") instanceof Map<?,?>&&Integer.valueOf(2).equals(((Map<?,?>)structuredResult.get("data")).get("count")));
    rejected=false;try{outputResult.invoke(null,plain,Map.of("type","object"));}catch(InvocationTargetException expected){rejected=expected.getCause() instanceof ApiException api&&"MODEL_OUTPUT_INVALID".equals(api.code());}
    check("nonempty-output-schema-still-rejects-plain-output",rejected);
    System.out.println("WORKBENCH_RUNTIME_RESULT passed="+passed+" failed="+failed);
}
/exit
