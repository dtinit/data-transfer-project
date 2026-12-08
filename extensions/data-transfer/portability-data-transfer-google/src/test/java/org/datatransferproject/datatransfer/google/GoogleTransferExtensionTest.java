/*
 * Copyright 2026 The Data Transfer Project Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.datatransferproject.datatransfer.google;

import static com.google.common.truth.Truth.assertThat;
import static java.util.stream.Collectors.toList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.datatransferproject.api.launcher.ExtensionContext;
import org.datatransferproject.api.launcher.Monitor;
import org.datatransferproject.datatransfer.google.signals.GoogleSignalHandler;
import org.datatransferproject.spi.cloud.storage.AppCredentialStore;
import org.datatransferproject.spi.cloud.storage.JobStore;
import org.datatransferproject.spi.transfer.idempotentexecutor.IdempotentImportExecutor;
import org.datatransferproject.spi.transfer.idempotentexecutor.IdempotentImportExecutorExtension;
import org.datatransferproject.spi.transfer.provider.SignalHandler;
import org.datatransferproject.spi.transfer.provider.SignalRequest;
import org.datatransferproject.spi.transfer.types.signals.EndTelemetry;
import org.datatransferproject.spi.transfer.types.signals.JobLifeCycle;
import org.datatransferproject.spi.transfer.types.signals.JobLifeCycle.EndReason;
import org.datatransferproject.spi.transfer.types.signals.JobLifeCycle.State;
import org.datatransferproject.spi.transfer.types.signals.StartTelemetry;
import org.datatransferproject.types.transfer.auth.AppCredentials;
import org.datatransferproject.types.transfer.auth.TokensAndUrlAuthData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

// End waits up to a minute for its report, so a test that hangs fails sooner instead.
@Timeout(30)
class GoogleTransferExtensionTest {

  private static final String TELEMETRY_URL =
      "https://dataportability.googleapis.com/v1:reportTransferTelemetry";
  private static final String JOB_ID = "8b0c4c7e-3f0a-4d4e-9a52-1d3c3b6f2a10";
  private static final long NOW = 1_792_072_800_000L;

  private final RecordingTransport transport = new RecordingTransport();
  private final AppCredentialStore appCredentialStore = mock(AppCredentialStore.class);
  private final ExtensionContext context = mock(ExtensionContext.class);
  private final List<String> infoLogs = new CopyOnWriteArrayList<>();
  private final Monitor monitor =
      new Monitor() {
        @Override
        public void info(Supplier<String> message, Object... data) {
          infoLogs.add(message.get());
        }
      };
  private final TokensAndUrlAuthData authData =
      new TokensAndUrlAuthData("access-token", "refresh-token", "https://oauth2.example.com/token");

  @BeforeEach
  void setUp() throws IOException {
    IdempotentImportExecutorExtension executorExtension =
        mock(IdempotentImportExecutorExtension.class);
    when(executorExtension.getRetryingIdempotentImportExecutor(any()))
        .thenReturn(mock(IdempotentImportExecutor.class));
    when(appCredentialStore.getAppCredentials("GOOGLE_KEY", "GOOGLE_SECRET"))
        .thenReturn(new AppCredentials("key", "secret"));
    when(context.getService(JobStore.class)).thenReturn(mock(JobStore.class));
    when(context.getService(HttpTransport.class)).thenReturn(transport);
    when(context.getService(JsonFactory.class)).thenReturn(GsonFactory.getDefaultInstance());
    when(context.getService(AppCredentialStore.class)).thenReturn(appCredentialStore);
    when(context.getService(IdempotentImportExecutorExtension.class)).thenReturn(executorExtension);
    when(context.getMonitor()).thenReturn(monitor);
    // Every setting has its default value.
    when(context.getSetting(anyString(), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
  }

  @Test
  void signalHandler_beforeInitialize_isTheDefaultHandler() {
    SignalHandler<?> handler = new GoogleTransferExtension().getSignalHandler();

    assertThat(handler).isNotNull();
    assertThat(handler).isNotInstanceOf(GoogleSignalHandler.class);
    assertThat(handler.supportsTelemetry()).isFalse();
  }

  @Test
  void signalHandler_withoutAppCredentials_isTheDefaultHandler() throws IOException {
    setTelemetrySetting(true);
    when(appCredentialStore.getAppCredentials(anyString(), anyString()))
        .thenThrow(new IOException("GOOGLE_KEY isn't set"));
    GoogleTransferExtension extension = new GoogleTransferExtension();

    extension.initialize(context);

    SignalHandler<?> handler = extension.getSignalHandler();
    assertThat(handler).isNotInstanceOf(GoogleSignalHandler.class);
    assertThat(handler.supportsTelemetry()).isFalse();
  }

  @Test
  void signalHandler_whenTheSettingIsntSet_isTheDefaultHandler_andReportsNothing()
      throws Exception {
    GoogleTransferExtension extension = new GoogleTransferExtension();

    extension.initialize(context);
    SignalHandler<?> handler = extension.getSignalHandler();
    sendStartAndEnd(handler);

    assertThat(handler).isNotInstanceOf(GoogleSignalHandler.class);
    assertThat(handler.supportsTelemetry()).isFalse();
    assertThat(transport.requests).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("settingsThatLeaveReportsOff")
  void signalHandler_whenTheSettingIsntTrue_isTheDefaultHandler(Object setting) {
    setTelemetrySetting(setting);
    GoogleTransferExtension extension = new GoogleTransferExtension();

    extension.initialize(context);

    SignalHandler<?> handler = extension.getSignalHandler();
    assertThat(handler).isNotInstanceOf(GoogleSignalHandler.class);
    assertThat(handler.supportsTelemetry()).isFalse();
  }

  static Stream<Object> settingsThatLeaveReportsOff() {
    return Stream.of(false, "false", "yes", 1);
  }

  @ParameterizedTest
  @MethodSource("settingsThatTurnReportsOn")
  void signalHandler_whenTheSettingIsTrue_isOneGoogleSignalHandler(Object setting) {
    setTelemetrySetting(setting);
    GoogleTransferExtension extension = new GoogleTransferExtension();

    extension.initialize(context);
    SignalHandler<?> handler = extension.getSignalHandler();
    // The worker can initialize the extension more than once.
    extension.initialize(context);

    assertThat(handler).isInstanceOf(GoogleSignalHandler.class);
    assertThat(handler.supportsTelemetry()).isTrue();
    assertThat(extension.getSignalHandler()).isSameAs(handler);
  }

  static Stream<Object> settingsThatTurnReportsOn() {
    return Stream.of(true, "true", " TRUE ");
  }

  @Test
  void signalHandler_reportsATransferIntoGooglePhotos_toGoogle() throws Exception {
    setTelemetrySetting(true);
    GoogleTransferExtension extension = new GoogleTransferExtension();
    extension.initialize(context);

    sendStartAndEnd(extension.getSignalHandler());

    assertThat(transport.requests).containsExactly(report("STARTED"), report("ENDED")).inOrder();
  }

  @Test
  void signalHandler_whenGoogleRejectsTheReports_sendsEachOnceAndLogsIt() throws Exception {
    // Google rejects reports from projects it hasn't set up for them.
    transport.status = 403;
    setTelemetrySetting(true);
    GoogleTransferExtension extension = new GoogleTransferExtension();
    extension.initialize(context);

    sendStartAndEnd(extension.getSignalHandler());

    assertThat(transport.requests).containsExactly(report("STARTED"), report("ENDED")).inOrder();
    List<String> rejections =
        infoLogs.stream().filter(log -> log.contains("HTTP 403")).collect(toList());
    assertThat(rejections).hasSize(2);
  }

  /**
   * Sets {@code googleTransferTelemetryEnabled} to {@code value}, as a deployment's YAML can: a
   * Boolean, a number, or a String if it's quoted.
   */
  private void setTelemetrySetting(Object value) {
    when(context.getSetting(eq("googleTransferTelemetryEnabled"), any())).thenReturn(value);
  }

  /** Sends a job's Start and End, the way the worker does for a transfer into Google Photos. */
  private void sendStartAndEnd(SignalHandler<?> handler) throws Exception {
    handler.sendSignal(
        request(JobLifeCycle.JOB_STARTED())
            .setStartTelemetry(StartTelemetry.builder().setTimestamp(NOW).build())
            .build(),
        authData,
        monitor);
    // End waits until the reports have gone out.
    handler.sendSignal(
        request(
                JobLifeCycle.builder()
                    .setState(State.ENDED)
                    .setEndReason(EndReason.SUCCESSFULLY_COMPLETED)
                    .build())
            .setEndTelemetry(
                EndTelemetry.builder()
                    .setTimestamp(NOW + 60_000)
                    .setTotalItemsFetched(10L)
                    .setTotalItemsFailedToFetch(0L)
                    .build())
            .build(),
        authData,
        monitor);
  }

  private static SignalRequest.Builder request(JobLifeCycle jobStatus) {
    return SignalRequest.builder()
        .setJobId(JOB_ID)
        .setDataType("PHOTOS")
        .setJobStatus(jobStatus)
        .setExportingService("APPLE")
        .setImportingService("GOOGLE");
  }

  /** The way {@link RecordingTransport} records a report for job state {@code state}. */
  private static String report(String state) {
    return "POST " + TELEMETRY_URL + " Bearer access-token " + state;
  }

  /**
   * Records each request as "METHOD URL AUTHORIZATION JOB_STATE", and answers it with {@link
   * #status}.
   */
  private static final class RecordingTransport extends MockHttpTransport {
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile int status = 200;

    @Override
    public LowLevelHttpRequest buildRequest(String method, String url) {
      return new MockLowLevelHttpRequest(url) {
        @Override
        public LowLevelHttpResponse execute() throws IOException {
          ByteArrayOutputStream body = new ByteArrayOutputStream();
          getStreamingContent().writeTo(body);
          String state =
              new ObjectMapper()
                  .readTree(body.toByteArray())
                  .path("jobStatus")
                  .path("state")
                  .asText();
          requests.add(
              method + " " + url + " " + getFirstHeaderValue("Authorization") + " " + state);
          return new MockLowLevelHttpResponse().setStatusCode(status);
        }
      };
    }
  }
}
