package dev.mikeciav.wisp.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Logs each notification instead of sending it. Only the title and the link are logged: the message may carry
 * text that came from the agent.
 */
@Component
public class LogNotifyActivities implements NotifyActivities {

    private static final Logger log = LoggerFactory.getLogger(LogNotifyActivities.class);

    @Override
    public void notify(String account, String title, String message, String clickUrl) {
        log.info("Notification for {}: {} ({})", account, title, clickUrl);
    }
}
