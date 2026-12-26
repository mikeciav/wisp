package dev.mikeciav.wisp.notify;

import io.temporal.activity.ActivityInterface;

/** Push notifications to the account's ntfy topic. GitHub does not notify about comments posted under one's own account. */
@ActivityInterface
public interface NotifyActivities {

    /**
     * Sends {@code message} to the account's ntfy topic with {@code title} and, when not blank, a click-through
     * {@code clickUrl}. Known secret values are redacted first. Never throws: a failed or skipped notification is logged.
     */
    void notify(String account, String title, String message, String clickUrl);
}
