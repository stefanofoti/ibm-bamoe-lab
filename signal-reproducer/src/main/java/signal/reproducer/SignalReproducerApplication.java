package signal.reproducer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = { "org.kie.kogito.**", "org.jbpm.**", "signal.reproducer.**" })
public class SignalReproducerApplication {
    public static void main(String[] args) {
        SpringApplication.run(SignalReproducerApplication.class, args);
    }
}
