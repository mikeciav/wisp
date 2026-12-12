package dev.mikeciav.wisp.ops;

import io.temporal.api.workflowservice.v1.GetSystemInfoRequest;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.serviceclient.WorkflowServiceStubs;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Real {@link TemporalPing}: calls GetSystemInfo through the starter's WorkflowServiceStubs bean. */
@Component
class StubsTemporalPing implements TemporalPing {

    private final WorkflowServiceStubs stubs;

    StubsTemporalPing(WorkflowServiceStubs stubs) {
        this.stubs = stubs;
    }

    @Override
    public String ping() {
        GetSystemInfoResponse info = stubs.blockingStub()
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .getSystemInfo(GetSystemInfoRequest.getDefaultInstance());
        return "serverVersion=" + info.getServerVersion();
    }
}
