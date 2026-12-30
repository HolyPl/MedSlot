import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

public class PublishDup {
    public static void main(String[] args) throws Exception {
        String exchange = args[0];
        String routingKey = args[1];
        String payloadFile = args[2];
        String pwFile = args[3];
        int times = Integer.parseInt(args[4]);
        String pw = Files.readString(Path.of(pwFile), StandardCharsets.UTF_8).trim();
        byte[] body = Files.readAllBytes(Path.of(payloadFile));
        var factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(45672);
        factory.setUsername("medslot");
        factory.setPassword(pw);
        factory.setConnectionTimeout(3000);
        try (var conn = factory.newConnection("int03-dup-publisher");
             var ch = conn.createChannel()) {
            var props = new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2).build();
            for (int i = 0; i < times; i++) {
                ch.basicPublish(exchange, routingKey, props, body);
            }
            System.out.println("PUBLISHED_DUPS=" + times + " EXCHANGE=" + exchange + " KEY=" + routingKey);
        }
    }
}
