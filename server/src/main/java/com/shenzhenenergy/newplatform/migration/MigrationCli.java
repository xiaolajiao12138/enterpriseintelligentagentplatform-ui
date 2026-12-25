package com.shenzhenenergy.newplatform.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;

/** 离线入口，默认只预检；不使用SpringApplication，不启动Web、调度、模型或存储客户端。 */
public final class MigrationCli {
    /** 执行preflight/import/verify；stdout为JSON行，失败退出1，绝不输出原始异常消息。 */
    public static void main(String[] args) {
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.println("--source-schema <schema> --target-schema <schema> [--phase preflight|import|verify] [--page-size 200] [--retained-fixtures <path>]");
            return;
        }
        ObjectMapper output = JsonMapper.builder().build(); MigrationEngine engine = null; int code = 1;
        try {
            MigrationOptions options = MigrationOptions.parse(args, System.getenv());
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.registerBean(MigrationOptions.class, () -> options); context.register(MigrationConfiguration.class); context.refresh();
                engine = new MigrationEngine(options, context.getBean(LegacySourceMapper.class), context.getBean(MigrationMapper.class),
                        context.getBean(ObjectMapper.class), context.getBean(TransactionTemplate.class),
                        List.copyOf(context.getBeansOfType(LegacyImportHandler.class).values()), value -> print(output, value));
                Map<String, Object> report = engine.run(); print(output, report); code = Boolean.TRUE.equals(report.get("ok")) ? 0 : 1;
            }
        } catch (Throwable failure) {
            code = 1;
            Map<String, Object> report = engine == null
                    ? Map.of("ok", false, "errorCode", failure instanceof MigrationFailure migration ? migration.code() : "OFFLINE_CONTEXT_FAILED",
                            "errorType", failure.getClass().getName()) : engine.failureReport(failure);
            print(output, report);
        }
        if (code != 0) System.exit(code);
    }

    private static void print(ObjectMapper output, Map<String, Object> value) {
        try { System.out.println(output.writeValueAsString(value)); }
        catch (Exception failure) { throw new MigrationFailure("SUMMARY_SERIALIZATION_FAILED"); }
    }

    private MigrationCli() {}
}
