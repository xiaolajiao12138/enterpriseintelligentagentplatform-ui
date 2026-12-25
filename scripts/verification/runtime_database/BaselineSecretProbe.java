import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;

/** 单独classpath复现旧代码无法从数据库恢复凭证，不写旧runtime目录。 */
public final class BaselineSecretProbe {
    public static void main(String[] args) {
        try {
            new SecretService(args[0], new ObjectMapper()).resolve("FILE:acceptance.credential");
            System.out.println("BASELINE_UNEXPECTED_SUCCESS");
            System.exit(1);
        } catch (ApiException expected) {
            if (expected.status() == 424 && expected.code().equals("DEPENDENCY_NOT_CONFIGURED")) {
                System.out.println("BASELINE_EMPTY_RUNTIME_424");
                System.exit(3);
            }
            System.exit(2);
        }
    }
}
