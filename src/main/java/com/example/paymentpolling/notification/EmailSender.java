package com.example.paymentpolling.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * Sends customer emails. {@code demo.email.mode=log} (default) just logs them so the demo runs
 * with nothing else installed; {@code smtp} sends through spring.mail.* (e.g. Mailpit from docker-compose).
 */
@Component
public class EmailSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    private final String mode;
    private final String from;
    private final ObjectProvider<JavaMailSender> mailSender;

    public EmailSender(@Value("${demo.email.mode:log}") String mode,
                       @Value("${demo.email.from}") String from,
                       ObjectProvider<JavaMailSender> mailSender) {
        this.mode = mode;
        this.from = from;
        this.mailSender = mailSender;
    }

    public void send(String to, String subject, String body) {
        if (!"smtp".equalsIgnoreCase(mode)) {
            log.info("[email:log] to={} subject=\"{}\"\n{}", to, subject, body);
            return;
        }
        var msg = new SimpleMailMessage();
        msg.setFrom(from);
        msg.setTo(to);
        msg.setSubject(subject);
        msg.setText(body);
        mailSender.getObject().send(msg); // throws on SMTP failure -> activity retries
    }
}
