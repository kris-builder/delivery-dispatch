package org.example.delivery;

import org.example.delivery.tracking.AiSupportProperties;
import org.example.delivery.tracking.RecipientContactProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({AiSupportProperties.class, RecipientContactProperties.class})
public class DeliveryApplication {

    public static void main(String[] args) {
        SpringApplication.run(DeliveryApplication.class, args);
    }

}
