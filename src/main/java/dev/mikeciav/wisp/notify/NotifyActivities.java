package dev.mikeciav.wisp.notify;

import io.temporal.activity.ActivityInterface;

/** Tells the account's owner that something happened that needs their attention. */
@ActivityInterface
public interface NotifyActivities {

    void notify(String account, String title, String message, String clickUrl);
}
