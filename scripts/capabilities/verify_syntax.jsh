import javax.tools.*;
import com.sun.source.util.JavacTask;
import java.nio.file.*;
import java.util.*;
// 只解析授权模块的Java语法，不编译并行代理仍在修改的共享源码。
var compiler = ToolProvider.getSystemJavaCompiler();
var diagnostics = new DiagnosticCollector<JavaFileObject>();
var manager = compiler.getStandardFileManager(diagnostics, null, null);
var paths = Files.walk(Path.of("server/src/main/java/com/shenzhenenergy/newplatform/capabilities")).filter(p -> p.toString().endsWith(".java")).map(Path::toFile).toList();
var units = manager.getJavaFileObjectsFromFiles(paths);
var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none", "--release", "21"), null, units);
for (var unit : task.parse()) { }
var failures = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
failures.forEach(System.out::println);
if (failures.isEmpty()) System.out.println("CAPABILITY_JAVA_SYNTAX_PASSED: files=" + paths.size()); else System.out.println("CAPABILITY_JAVA_SYNTAX_FAILED: errors=" + failures.size());
manager.close();
/exit
