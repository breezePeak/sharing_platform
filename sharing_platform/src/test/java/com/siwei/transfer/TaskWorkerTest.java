package com.siwei.transfer;

import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TaskWorkerTest {
    @Test void retainsFtpStatusAndHidesUnstructuredErrorMessages() {
        assertThat(TaskWorker.safe(new IOException("LIST_FTP_425"))).isEqualTo("LIST_FTP_425");
        assertThat(TaskWorker.safe(new IOException("READ_OPEN_FTP_425"))).isEqualTo("READ_OPEN_FTP_425");
        assertThat(TaskWorker.safe(new IOException("Unexpected server message"))).isEqualTo("IOException");
    }
}
