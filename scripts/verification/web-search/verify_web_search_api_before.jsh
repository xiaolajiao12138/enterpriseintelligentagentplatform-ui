import java.util.*;
import com.shenzhenenergy.newplatform.capabilities.*;
import com.shenzhenenergy.newplatform.identity.*;
int passed=0;
int failed=0;
try {var service=Class.forName("com.shenzhenenergy.newplatform.capabilities.WebSearchService");service.getMethod("validateConfig",Map.class);service.getMethod("inputSchema");service.getMethod("execute",CapabilityHttpClient.class,ExecutionScope.class,Map.class,Map.class);passed++;System.out.println("PASS web-search-public-api");}catch(Exception error){failed++;System.out.println("FAIL web-search-public-api " + error.getClass().getSimpleName()+": "+error.getMessage());}
System.out.println("WEB_SEARCH_RESULT: passed="+passed+", failed="+failed);
/exit
