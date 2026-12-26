package dev.mikeciav.wisp.notify;

import org.springframework.stereotype.Component;

@Component
public class NotifyActivitiesImpl implements NotifyActivities {

    private final NtfyClient ntfy;

    public NotifyActivitiesImpl(NtfyClient ntfy) {
        this.ntfy = ntfy;
    }

    @Override
    public void notify(String account, String title, String message, String clickUrl) {
        ntfy.send(account, title, message, clickUrl);
    }
}
