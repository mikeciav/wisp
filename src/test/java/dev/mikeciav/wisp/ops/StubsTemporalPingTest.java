package dev.mikeciav.wisp.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.temporal.api.workflowservice.v1.GetSystemInfoRequest;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc.WorkflowServiceBlockingStub;
import io.temporal.serviceclient.WorkflowServiceStubs;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class StubsTemporalPingTest {

    @Test
    void pingsWithAFiveSecondDeadlineAndReportsTheServerVersion() {
        WorkflowServiceStubs stubs = mock(WorkflowServiceStubs.class);
        WorkflowServiceBlockingStub blocking = mock(WorkflowServiceBlockingStub.class);
        WorkflowServiceBlockingStub withDeadline = mock(WorkflowServiceBlockingStub.class);
        when(stubs.blockingStub()).thenReturn(blocking);
        when(blocking.withDeadlineAfter(5, TimeUnit.SECONDS)).thenReturn(withDeadline);
        when(withDeadline.getSystemInfo(any(GetSystemInfoRequest.class)))
                .thenReturn(GetSystemInfoResponse.newBuilder().setServerVersion("1.32.3").build());

        String result = new StubsTemporalPing(stubs).ping();

        assertThat(result).isEqualTo("serverVersion=1.32.3");
        verify(blocking).withDeadlineAfter(5, TimeUnit.SECONDS);
    }
}
