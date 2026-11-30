package group.cyt.common;

import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.catalog.BuiltinCatalog;
import java.nio.charset.StandardCharsets;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("group.cyt.common.module.system.mapper")
public class GatewayApplication {
  public static void main(String[] args) {
    if (args.length == 1 && args[0].equals("--export-catalog")) {
      String catalog = JsonUtils.write(BuiltinCatalog.standard().export());
      System.out.writeBytes((catalog + "\n").getBytes(StandardCharsets.UTF_8));
      return;
    }
    SpringApplication.run(GatewayApplication.class, args);
  }
}
