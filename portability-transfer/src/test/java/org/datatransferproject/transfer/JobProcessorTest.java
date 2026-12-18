/*
 * Copyright 2023 The Data Transfer Project Authors.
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

package org.datatransferproject.transfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Stopwatch;
import com.google.common.util.concurrent.AbstractScheduledService.Scheduler;
import com.google.inject.Provider;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.datatransferproject.api.launcher.DtpInternalMetricRecorder;
import org.datatransferproject.api.launcher.ExtensionContext;
import org.datatransferproject.api.launcher.Monitor;
import org.datatransferproject.spi.cloud.storage.JobStore;
import org.datatransferproject.spi.cloud.types.JobAuthorization;
import org.datatransferproject.spi.cloud.types.PortabilityJob;
import org.datatransferproject.spi.transfer.hooks.JobHooks;
import org.datatransferproject.spi.transfer.provider.SignalHandler;
import org.datatransferproject.spi.transfer.provider.SignalRequest;
import org.datatransferproject.spi.transfer.security.AuthDataDecryptService;
import org.datatransferproject.spi.transfer.types.CopyException;
import org.datatransferproject.spi.transfer.types.CopyExceptionWithFailureReason;
import org.datatransferproject.spi.transfer.types.DestinationMemoryFullException;
import org.datatransferproject.spi.transfer.types.FailureReasons;
import org.datatransferproject.spi.transfer.types.InvalidTokenException;
import org.datatransferproject.spi.transfer.types.signals.JobLifeCycle.EndReason;
import org.datatransferproject.spi.transfer.types.signals.JobLifeCycle.State;
import org.datatransferproject.transfer.copier.InMemoryDataCopier;
import org.datatransferproject.transfer.copier.TelemetryCounters;
import org.datatransferproject.types.common.ExportInformation;
import org.datatransferproject.types.common.models.DataVertical;
import org.datatransferproject.types.transfer.auth.AuthData;
import org.datatransferproject.types.transfer.auth.AuthDataPair;
import org.datatransferproject.types.transfer.errors.ErrorDetail;
import org.datatransferproject.types.transfer.retry.RetryException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

public class JobProcessorTest {

  private UUID jobId;
  private UUID recurringJobId;
  private ExportInformation exportInfo;
  private AuthData exportAuthData;
  private AuthData importAuthData;
  private InMemoryDataCopier copier;
  private Provider<SignalHandler> importSignalHandlerProvider;
  private Provider<SignalHandler> exportSignalHandlerProvider;
  private SignalHandler importSignalHandler;
  private SignalHandler exportSignalHandler;
  private JobAuthorization jobAuthorization;
  private PortabilityJob job;
  private AuthDataDecryptService decryptionService;
  private ObjectMapper objectMapper;
  private JobStore jobStore;

  private static class TestJobProcessor extends JobProcessor {

    public TestJobProcessor(JobStore jobStore,
      InMemoryDataCopier copier,
      ObjectMapper objectMapper,
      AuthDataDecryptService decryptionService,
      Boolean transferSignalEnabled,
      Provider<SignalHandler> importSignalHandler,
      Provider<SignalHandler> exportSignalHandler) {
      this(
          jobStore,
          copier,
          objectMapper,
          decryptionService,
          new TransferSignals(
              exportSignalHandler,
              importSignalHandler,
              transferSignalEnabled,
              false,
              TransferSignals.DEFAULT_HEARTBEAT_INTERVAL,
              Optional.empty(),
              TransferSignals.CANCEL_END_TIMEOUT,
              Mockito.mock(Monitor.class),
              Clock.systemUTC()));
    }

    public TestJobProcessor(JobStore jobStore,
      InMemoryDataCopier copier,
      ObjectMapper objectMapper,
      AuthDataDecryptService decryptionService,
      TransferSignals signals) {
      super(
          jobStore,
          Mockito.mock(JobHooks.class),
          objectMapper,
          copier,
          decryptionService,
          signals,
          Mockito.mock(Monitor.class),
          Mockito.mock(DtpInternalMetricRecorder.class)
      );
    }
  }

  private TestJobProcessor processor;

  @Before
  public void setUp() throws JsonProcessingException {
    importAuthData = exportAuthData = Mockito.mock(AuthData.class);
    jobId = UUID.randomUUID();
    recurringJobId = UUID.randomUUID();
    exportInfo = Mockito.mock(ExportInformation.class);
    copier = Mockito.mock(InMemoryDataCopier.class);
    importSignalHandlerProvider = (Provider<SignalHandler>) Mockito.mock(Provider.class);
    exportSignalHandlerProvider = (Provider<SignalHandler>) Mockito.mock(Provider.class);

    final String encryptionScheme = "testEncryptionScheme";

    jobAuthorization = Mockito.mock(JobAuthorization.class);
    Mockito.when(jobAuthorization.encryptionScheme()).thenReturn(encryptionScheme);
    Mockito.when(jobAuthorization.encryptedAuthData()).thenReturn("encryptedData");

    job = Mockito.mock(PortabilityJob.class);
    Mockito.when(job.jobAuthorization()).thenReturn(jobAuthorization);

    jobStore = Mockito.mock(JobStore.class);
    Mockito.when(jobStore.findJob(eq(jobId))).thenReturn(job);

    AuthDataPair pair = Mockito.mock(AuthDataPair.class);
    Mockito.when(pair.getExportAuthData()).thenReturn("");
    Mockito.when(pair.getImportAuthData()).thenReturn("");

    decryptionService = Mockito.mock(AuthDataDecryptService.class);
    Mockito.when(decryptionService.decrypt(anyString(), any(byte[].class))).thenReturn(pair);
    Mockito.when(decryptionService.canHandle(eq(encryptionScheme))).thenReturn(true);

    objectMapper = Mockito.mock(ObjectMapper.class);
    Mockito.when(objectMapper.readValue(anyString(), eq(AuthData.class)))
      .thenReturn(exportAuthData, importAuthData);

    processor = Mockito.spy(
      new TestJobProcessor(jobStore,
        copier,
        objectMapper,
        decryptionService,
        Boolean.TRUE,
        importSignalHandlerProvider,
        exportSignalHandlerProvider));

    importSignalHandler = Mockito.mock(SignalHandler.class);
    exportSignalHandler = Mockito.mock(SignalHandler.class);

    Mockito.when(importSignalHandlerProvider.get()).thenReturn(importSignalHandler);
    Mockito.when(exportSignalHandlerProvider.get()).thenReturn(exportSignalHandler);

    JobMetadata.reset();
  }

  @After
  public void cleanUp() {
    JobMetadata.reset();
  }

  @Test
  public void processJobGetsErrorsEvenWhenCopyThrows() throws CopyException, IOException, RetryException {
    JobMetadata.init(
      jobId,
      "".getBytes(),
      DataVertical.BLOBS,
      "",
      "",
      Stopwatch.createStarted());
    Mockito.doThrow(new CopyException("error", new Exception())).when(copier)
        .copy(importAuthData, exportAuthData, jobId, Optional.of(exportInfo));
    processor.processJob();
    Mockito.verify(copier).getErrors(jobId);

    Mockito.verify(importSignalHandlerProvider, Mockito.times(1)).get();
    Mockito.verify(importSignalHandler, Mockito.times(1))
      .sendSignal(any(SignalRequest.class), eq(importAuthData), any(Monitor.class));

    Mockito.verify(exportSignalHandlerProvider, Mockito.times(1)).get();
    Mockito.verify(exportSignalHandler, Mockito.times(1))
      .sendSignal(any(SignalRequest.class), eq(exportAuthData), any(Monitor.class));
  }

  @Test
  public void processJobCopiesSuccessfully() throws CopyException, IOException, RetryException {
    JobMetadata.init(
      jobId,
      "".getBytes(),
      DataVertical.BLOBS,
      "",
      "",
      Stopwatch.createUnstarted());
    Mockito.doThrow(new CopyException("error", new Exception())).when(copier)
      .copy(importAuthData, exportAuthData, jobId, Optional.of(exportInfo));
    processor.processJob();
    Mockito.verify(copier).getErrors(jobId);

    Mockito.verify(importSignalHandlerProvider, Mockito.times(2)).get();
    Mockito.verify(importSignalHandler, Mockito.times(2))
      .sendSignal(any(SignalRequest.class), eq(importAuthData), any(Monitor.class));

    Mockito.verify(exportSignalHandlerProvider, Mockito.times(2)).get();
    Mockito.verify(exportSignalHandler, Mockito.times(2))
      .sendSignal(any(SignalRequest.class), eq(exportAuthData), any(Monitor.class));
  }

  @Test
  public void processJobCopiesSuccessfullyWithTransferSignalDisabled() throws CopyException,
    IOException, RetryException {
    processor = Mockito.spy(
      new TestJobProcessor(jobStore,
        copier,
        objectMapper,
        decryptionService,
        Boolean.FALSE,
        importSignalHandlerProvider,
        exportSignalHandlerProvider));

    JobMetadata.init(
      jobId,
      "".getBytes(),
      DataVertical.BLOBS,
      "",
      "",
      Stopwatch.createUnstarted());

    assertTrue(JobMetadata.getRecurringJobId().isEmpty());

    Mockito.doThrow(new CopyException("error", new Exception())).when(copier)
      .copy(importAuthData, exportAuthData, jobId, Optional.of(exportInfo));
    processor.processJob();
    Mockito.verify(copier).getErrors(jobId);

    Mockito.verify(importSignalHandlerProvider, Mockito.never()).get();
    Mockito.verify(importSignalHandler, Mockito.never())
      .sendSignal(any(SignalRequest.class), eq(importAuthData), any(Monitor.class));

    Mockito.verify(exportSignalHandlerProvider, Mockito.never()).get();
    Mockito.verify(exportSignalHandler, Mockito.never())
      .sendSignal(any(SignalRequest.class), eq(exportAuthData), any(Monitor.class));
  }

  @Test
  public void testInitJobMetadataWithRecurringId() throws CopyException,
    IOException, RetryException {
    processor = Mockito.spy(
      new TestJobProcessor(jobStore,
        copier,
        objectMapper,
        decryptionService,
        Boolean.FALSE,
        importSignalHandlerProvider,
        exportSignalHandlerProvider));

    JobMetadata.init(
      jobId,
      recurringJobId,
      "".getBytes(),
      DataVertical.BLOBS,
      "",
      "",
      Stopwatch.createUnstarted());

    assertEquals(jobId, JobMetadata.getJobId());
    assertEquals(recurringJobId, JobMetadata.getRecurringJobId().get());
  }

  @Test
  public void runtimeExceptionFromAHandlerAtStart_failsTheJob_afterBothHandlersGetStart()
      throws Exception {
    initJobMetadata();
    Mockito.doThrow(new IllegalStateException("handler bug"))
        .when(exportSignalHandler)
        .sendSignal(withState(State.STARTED), any(), any());

    processor.processJob();

    Mockito.verify(copier, Mockito.never()).copy(any(), any(), any(), any());
    Mockito.verify(importSignalHandler).sendSignal(withState(State.STARTED), any(), any());
    Mockito.verify(importSignalHandler).sendSignal(withState(State.ENDED), any(), any());
    Mockito.verify(exportSignalHandler).sendSignal(withState(State.ENDED), any(), any());
  }

  @Test
  public void runtimeExceptionFromAHandlerAtEnd_stillFinishesTheJob() throws Exception {
    initJobMetadata();
    Mockito.doThrow(new IllegalStateException("handler bug"))
        .when(exportSignalHandler)
        .sendSignal(withState(State.ENDED), any(), any());

    processor.processJob();

    Mockito.verify(importSignalHandler).sendSignal(withState(State.ENDED), any(), any());
    // JobMetadata.reset() is the last step of finally.
    assertFalse(JobMetadata.isInitialized());
  }

  @Test
  public void telemetryOn_optedInHandlerGetsStartAndEndTelemetry_otherHandlerDoesNot()
      throws Exception {
    initJobMetadata();
    TelemetryCounters counters = Mockito.mock(TelemetryCounters.class);
    Mockito.when(counters.itemsFetched()).thenReturn(3L);
    Mockito.when(copier.getTelemetryCounters()).thenReturn(Optional.of(counters));
    Mockito.when(importSignalHandler.supportsTelemetry()).thenReturn(true);
    processor =
        new TestJobProcessor(
            jobStore,
            copier,
            objectMapper,
            decryptionService,
            new TransferSignals(
                exportSignalHandlerProvider,
                importSignalHandlerProvider,
                true,
                true,
                Duration.ofHours(1),
                Optional.of(Duration.ofDays(7)),
                TransferSignals.CANCEL_END_TIMEOUT,
                Mockito.mock(Monitor.class),
                Clock.systemUTC()));

    processor.processJob();

    ArgumentCaptor<SignalRequest> toImport = ArgumentCaptor.forClass(SignalRequest.class);
    Mockito.verify(importSignalHandler, Mockito.times(2))
        .sendSignal(toImport.capture(), any(), any());
    assertNotNull(toImport.getAllValues().get(0).startTelemetry());
    SignalRequest end = toImport.getAllValues().get(1);
    assertEquals(EndReason.SUCCESSFULLY_COMPLETED, end.jobStatus().endReason());
    assertNull(end.jobStatus().failureReason());
    assertEquals(Long.valueOf(3), end.endTelemetry().totalItemsFetched());

    ArgumentCaptor<SignalRequest> toExport = ArgumentCaptor.forClass(SignalRequest.class);
    Mockito.verify(exportSignalHandler, Mockito.times(2))
        .sendSignal(toExport.capture(), any(), any());
    for (SignalRequest request : toExport.getAllValues()) {
      assertNull(request.startTelemetry());
      assertNull(request.endTelemetry());
    }
  }

  @Test
  public void partiallyCompletedJob_watcherPollsWhenStoreIsMarkedErrored_sendsPartiallyCompleted()
      throws Exception {
    initJobMetadata();
    TelemetryCounters counters = Mockito.mock(TelemetryCounters.class);
    Mockito.when(copier.getTelemetryCounters()).thenReturn(Optional.of(counters));
    Mockito.when(copier.getErrors(jobId))
        .thenReturn(
            List.of(ErrorDetail.builder().setId("item-1").setTitle("t").setException("e").build()));
    Mockito.when(importSignalHandler.supportsTelemetry()).thenReturn(true);
    TransferSignals signals =
        new TransferSignals(
            exportSignalHandlerProvider,
            importSignalHandlerProvider,
            true,
            true,
            Duration.ofHours(1),
            Optional.empty(),
            TransferSignals.CANCEL_END_TIMEOUT,
            Mockito.mock(Monitor.class),
            Clock.systemUTC());
    JobHooks hooks = Mockito.mock(JobHooks.class);
    AtomicBoolean watcherDoneWhenHooksRan = new AtomicBoolean();
    CompletableFuture<Void>[] watcher = new CompletableFuture[1];
    Mockito.doAnswer(
            invocation -> {
              // A cancel watcher that's stopping the job anyway (for a cancel, or an ERROR it saw
              // just before claimEnd) sends End from its thread as the job writes ERROR.
              watcher[0] =
                  CompletableFuture.runAsync(() -> signals.sendEndOnCancel(EndReason.ERRORED));
              Thread.sleep(100);
              return null;
            })
        .when(jobStore)
        .markJobAsFinished(jobId, PortabilityJob.State.ERROR);
    Mockito.doAnswer(
            invocation -> {
              watcherDoneWhenHooksRan.set(watcher[0].isDone());
              return null;
            })
        .when(hooks)
        .jobFinished(jobId, false);
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            hooks,
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            Mockito.mock(DtpInternalMetricRecorder.class));

    jobProcessor.processJob();
    watcher[0].get(10, TimeUnit.SECONDS);

    assertFalse(watcherDoneWhenHooksRan.get());
    ArgumentCaptor<SignalRequest> toImport = ArgumentCaptor.forClass(SignalRequest.class);
    Mockito.verify(importSignalHandler, Mockito.times(2))
        .sendSignal(toImport.capture(), any(), any());
    SignalRequest end = toImport.getAllValues().get(1);
    assertEquals(EndReason.PARTIALLY_COMPLETED, end.jobStatus().endReason());
    assertNotNull(end.endTelemetry());
  }

  @Test
  public void hooksThrow_optedInHandlerStillGetsTheEnd_andTheCancelWatcherIsNotLeftWaiting()
      throws Exception {
    initJobMetadata();
    TelemetryCounters counters = Mockito.mock(TelemetryCounters.class);
    Mockito.when(copier.getTelemetryCounters()).thenReturn(Optional.of(counters));
    Mockito.when(importSignalHandler.supportsTelemetry()).thenReturn(true);
    TransferSignals signals = transferSignals(true);
    IllegalStateException failure = new IllegalStateException("hook bug");
    AtomicReference<CompletableFuture<Void>> watcher = new AtomicReference<>();
    JobHooks hooks = Mockito.mock(JobHooks.class);
    Mockito.doAnswer(
            invocation -> {
              // The user cancels while the hooks run, so the cancel watcher waits for the job's
              // End.
              watcher.set(
                  CompletableFuture.runAsync(
                      () -> signals.sendEndOnCancel(EndReason.USER_CANCELLED)));
              Thread.sleep(100);
              throw failure;
            })
        .when(hooks)
        .jobFinished(jobId, true);
    DtpInternalMetricRecorder metrics = Mockito.mock(DtpInternalMetricRecorder.class);
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            hooks,
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            metrics);

    assertSame(failure, assertThrows(IllegalStateException.class, jobProcessor::processJob));
    watcher.get().get(10, TimeUnit.SECONDS);

    ArgumentCaptor<SignalRequest> toImport = ArgumentCaptor.forClass(SignalRequest.class);
    Mockito.verify(importSignalHandler, Mockito.times(2))
        .sendSignal(toImport.capture(), any(), any());
    SignalRequest end = toImport.getAllValues().get(1);
    assertEquals(EndReason.SUCCESSFULLY_COMPLETED, end.jobStatus().endReason());
    assertNotNull(end.endTelemetry());
    // As before telemetry, the other handler gets no End, and the rest of finally is skipped.
    Mockito.verify(exportSignalHandler, Mockito.never())
        .sendSignal(withState(State.ENDED), any(), any());
    Mockito.verify(metrics, Mockito.never())
        .finishedJob(any(), any(), any(), Mockito.anyBoolean(), any());
    assertTrue(JobMetadata.isInitialized());
  }

  @Test
  public void hooksThrow_withoutTelemetry_noHandlerGetsEnd_asBefore() throws Exception {
    initJobMetadata();
    JobHooks hooks = Mockito.mock(JobHooks.class);
    Mockito.doThrow(new IllegalStateException("hook bug")).when(hooks).jobFinished(jobId, true);
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            hooks,
            objectMapper,
            copier,
            decryptionService,
            transferSignals(false),
            Mockito.mock(Monitor.class),
            Mockito.mock(DtpInternalMetricRecorder.class));

    assertThrows(IllegalStateException.class, jobProcessor::processJob);

    Mockito.verify(exportSignalHandler).sendSignal(withState(State.STARTED), any(), any());
    Mockito.verify(importSignalHandler).sendSignal(withState(State.STARTED), any(), any());
    Mockito.verify(exportSignalHandler, Mockito.never())
        .sendSignal(withState(State.ENDED), any(), any());
    Mockito.verify(importSignalHandler, Mockito.never())
        .sendSignal(withState(State.ENDED), any(), any());
  }

  @Test
  public void jobWithErrors_watcherPollsWhileEndGoesOut_leavesTheJobToFinish_telemetryOn()
      throws Exception {
    assertWatcherLeavesAFinishingJobToFinish(true);
  }

  @Test
  public void jobWithErrors_watcherPollsWhileEndGoesOut_leavesTheJobToFinish_telemetryOff()
      throws Exception {
    // The common case, where the watcher used to stop the worker straight away.
    assertWatcherLeavesAFinishingJobToFinish(false);
  }

  private void assertWatcherLeavesAFinishingJobToFinish(boolean telemetryEnabled)
      throws Exception {
    initJobMetadata();
    TelemetryCounters counters = Mockito.mock(TelemetryCounters.class);
    Mockito.when(copier.getTelemetryCounters()).thenReturn(Optional.of(counters));
    Mockito.when(copier.getErrors(jobId))
        .thenReturn(
            List.of(ErrorDetail.builder().setId("item-1").setTitle("t").setException("e").build()));
    Mockito.when(importSignalHandler.supportsTelemetry()).thenReturn(true);
    TransferSignals signals = transferSignals(telemetryEnabled);
    Runnable exit = Mockito.mock(Runnable.class);
    DtpInternalMetricRecorder watcherMetrics = Mockito.mock(DtpInternalMetricRecorder.class);
    JobCancelWatchingService watcher =
        new JobCancelWatchingService(
            jobStore,
            Scheduler.newFixedDelaySchedule(0, 1, TimeUnit.HOURS),
            Mockito.mock(Monitor.class),
            watcherMetrics,
            signals,
            exit);
    // The watcher polls right after the job writes ERROR to the store, and sees it.
    CountDownLatch watcherSawError = new CountDownLatch(1);
    Mockito.when(job.state())
        .thenAnswer(
            invocation -> {
              watcherSawError.countDown();
              return PortabilityJob.State.ERROR;
            });
    AtomicReference<CompletableFuture<Void>> watcherRun = new AtomicReference<>();
    Mockito.doAnswer(
            invocation -> {
              watcherRun.set(CompletableFuture.runAsync(watcher::runOneIteration));
              return null;
            })
        .when(jobStore)
        .markJobAsFinished(jobId, PortabilityJob.State.ERROR);
    // A handler is still sending End when the watcher acts, as one that waits for its End to go
    // out can be.
    Mockito.doAnswer(
            invocation -> {
              assertTrue(watcherSawError.await(10, TimeUnit.SECONDS));
              Thread.sleep(200);
              return null;
            })
        .when(importSignalHandler)
        .sendSignal(withState(State.ENDED), any(), any());
    DtpInternalMetricRecorder metrics = Mockito.mock(DtpInternalMetricRecorder.class);
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            Mockito.mock(JobHooks.class),
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            metrics);

    jobProcessor.processJob();
    watcherRun.get().get(10, TimeUnit.SECONDS);

    // The watcher left the job to finish, rather than handling an errored job and stopping the
    // worker as soon as End was out.
    Mockito.verify(exit, Mockito.never()).run();
    Mockito.verify(jobStore, Mockito.never()).abandonJob(any(), any());
    Mockito.verifyNoInteractions(watcherMetrics);
    Mockito.verify(metrics).finishedJob(any(), any(), any(), eq(false), any());
  }

  @Test
  public void jobWithErrors_endStuckPastTheTimeout_watcherReportsItAndStopsTheWorker()
      throws Exception {
    initJobMetadata();
    Mockito.when(copier.getErrors(jobId))
        .thenReturn(
            List.of(ErrorDetail.builder().setId("item-1").setTitle("t").setException("e").build()));
    TransferSignals signals = transferSignals(false, Duration.ofMillis(200));
    CountDownLatch workerStopped = new CountDownLatch(1);
    DtpInternalMetricRecorder watcherMetrics = Mockito.mock(DtpInternalMetricRecorder.class);
    JobCancelWatchingService watcher =
        new JobCancelWatchingService(
            jobStore,
            Scheduler.newFixedDelaySchedule(0, 1, TimeUnit.HOURS),
            Mockito.mock(Monitor.class),
            watcherMetrics,
            signals,
            workerStopped::countDown);
    Mockito.when(job.state()).thenReturn(PortabilityJob.State.ERROR);
    AtomicReference<CompletableFuture<Void>> watcherRun = new AtomicReference<>();
    Mockito.doAnswer(
            invocation -> {
              // The watcher polls right after the job writes ERROR to the store.
              watcherRun.set(CompletableFuture.runAsync(watcher::runOneIteration));
              return null;
            })
        .when(jobStore)
        .markJobAsFinished(jobId, PortabilityJob.State.ERROR);
    // A handler is stuck sending End until the watcher stops the worker.
    Mockito.doAnswer(
            invocation -> {
              assertTrue(workerStopped.await(10, TimeUnit.SECONDS));
              return null;
            })
        .when(importSignalHandler)
        .sendSignal(withState(State.ENDED), any(), any());
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            Mockito.mock(JobHooks.class),
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            Mockito.mock(DtpInternalMetricRecorder.class));

    jobProcessor.processJob();
    watcherRun.get().get(10, TimeUnit.SECONDS);

    // The job didn't finish within the timeout, so the watcher reported it as errored, as before,
    // and stopped the worker.
    assertEquals(0, workerStopped.getCount());
    Mockito.verify(jobStore).abandonJob(jobId, PortabilityJob.State.ERROR.toString());
    Mockito.verify(watcherMetrics)
        .recordGenericMetric(any(), any(), eq(PortabilityJob.State.ERROR.toString()), any());
  }

  @Test
  public void jobIsMarkedDoneLast_afterEndAndTheJobsMetrics() throws Exception {
    initJobMetadata();
    TransferSignals signals = Mockito.spy(transferSignals(false));
    DtpInternalMetricRecorder metrics = Mockito.mock(DtpInternalMetricRecorder.class);
    Monitor monitor = Mockito.mock(Monitor.class);
    AtomicBoolean metadataResetWhenDone = new AtomicBoolean();
    Mockito.doAnswer(
            invocation -> {
              metadataResetWhenDone.set(!JobMetadata.isInitialized());
              return invocation.callRealMethod();
            })
        .when(signals)
        .jobDone();
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            Mockito.mock(JobHooks.class),
            objectMapper,
            copier,
            decryptionService,
            signals,
            monitor,
            metrics);

    jobProcessor.processJob();

    InOrder order = Mockito.inOrder(signals, jobStore, metrics, monitor);
    order.verify(signals).claimEnd();
    order.verify(jobStore).markJobAsFinished(eq(jobId), any());
    order.verify(signals).sendEnd(any(), any(), any(), any());
    order.verify(metrics).finishedJob(any(), any(), any(), Mockito.anyBoolean(), any());
    order.verify(monitor).flushLogs();
    order.verify(signals).jobDone();
    assertTrue(metadataResetWhenDone.get());
    // Only then: marking it done earlier would let a waiting cancel watcher stop waiting while a
    // handler is still stuck sending End.
    Mockito.verify(signals, Mockito.times(1)).jobDone();
  }

  @Test
  public void hooksThrow_jobIsStillMarkedDone() throws Exception {
    initJobMetadata();
    JobHooks hooks = Mockito.mock(JobHooks.class);
    Mockito.doThrow(new IllegalStateException("hook bug")).when(hooks).jobFinished(jobId, true);
    TransferSignals signals = Mockito.spy(transferSignals(false));
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            hooks,
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            Mockito.mock(DtpInternalMetricRecorder.class));

    assertThrows(IllegalStateException.class, jobProcessor::processJob);

    // So a cancel watcher waiting for the job to finish doesn't wait out its timeout.
    Mockito.verify(signals).jobDone();
  }

  @Test
  public void metricsThrow_jobIsStillMarkedDone() throws Exception {
    initJobMetadata();
    DtpInternalMetricRecorder metrics = Mockito.mock(DtpInternalMetricRecorder.class);
    Mockito.doThrow(new IllegalStateException("metrics bug"))
        .when(metrics)
        .finishedJob(any(), any(), any(), Mockito.anyBoolean(), any());
    TransferSignals signals = Mockito.spy(transferSignals(false));
    JobProcessor jobProcessor =
        new JobProcessor(
            jobStore,
            Mockito.mock(JobHooks.class),
            objectMapper,
            copier,
            decryptionService,
            signals,
            Mockito.mock(Monitor.class),
            metrics);

    assertThrows(IllegalStateException.class, jobProcessor::processJob);

    // So a cancel watcher waiting for the job to finish doesn't wait out its timeout.
    Mockito.verify(signals).jobDone();
  }

  @Test
  public void copyFailsWithAKnownReason_optedInHandlerGetsItInEnd_otherHandlerDoesNot()
      throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new DestinationMemoryFullException("The destination is full", null))
        .when(copier)
        .copy(any(), any(), any(), any());

    jobProcessor(Mockito.mock(JobHooks.class), transferSignals(true)).processJob();

    assertEquals(
        FailureReasons.DESTINATION_FULL, endTo(importSignalHandler).jobStatus().failureReason());
    SignalRequest otherEnd = endTo(exportSignalHandler);
    assertNull(otherEnd.jobStatus().failureReason());
    assertEquals(EndReason.PARTIALLY_COMPLETED, otherEnd.jobStatus().endReason());
    // The job store gets the reason, as before.
    Mockito.verify(jobStore).addFailureReasonToJob(jobId, "DESTINATION_FULL");
  }

  @Test
  public void copyFailsWithAReasonOutsideFailureReasons_endHasNoFailureReason() throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    // An exception can give a string outside FailureReasons as its reason, such as a message. End
    // only carries a reason that is exactly one of FailureReasons, even if the string names one.
    String message = "UPLOAD_ERROR: the upload server answered HTTP 503";
    Mockito.doThrow(
            new CopyExceptionWithFailureReason(message, null) {
              @Override
              public String getFailureReason() {
                return message;
              }
            })
        .when(copier)
        .copy(any(), any(), any(), any());

    jobProcessor(Mockito.mock(JobHooks.class), transferSignals(true)).processJob();

    assertNull(endTo(importSignalHandler).jobStatus().failureReason());
    Mockito.verify(jobStore).addFailureReasonToJob(jobId, message);
  }

  @Test
  public void copyFailsWithAKnownReason_thenHooksThrow_optedInHandlerStillGetsIt()
      throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new InvalidTokenException("The token was revoked", null))
        .when(copier)
        .copy(any(), any(), any(), any());
    JobHooks hooks = Mockito.mock(JobHooks.class);
    Mockito.doThrow(new IllegalStateException("hook bug")).when(hooks).jobFinished(jobId, false);

    assertThrows(
        IllegalStateException.class,
        () -> jobProcessor(hooks, transferSignals(true)).processJob());

    assertEquals(
        FailureReasons.INVALID_TOKEN, endTo(importSignalHandler).jobStatus().failureReason());
  }

  @Test
  public void copyFailsWithAKnownReason_thenHooksThrow_telemetryOff_noHandlerGetsEnd()
      throws Exception {
    initJobMetadata();
    // The import handler opts in and the copier keeps counters, so only the setting turns
    // telemetry off.
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new InvalidTokenException("The token was revoked", null))
        .when(copier)
        .copy(any(), any(), any(), any());
    JobHooks hooks = Mockito.mock(JobHooks.class);
    Mockito.doThrow(new IllegalStateException("hook bug")).when(hooks).jobFinished(jobId, false);

    assertThrows(
        IllegalStateException.class,
        () -> jobProcessor(hooks, transferSignals(false)).processJob());

    // Both handlers got Start, but sendEndOnFailure sends nothing without telemetry, so as before
    // telemetry, neither gets End.
    Mockito.verify(exportSignalHandler).sendSignal(withState(State.STARTED), any(), any());
    Mockito.verify(importSignalHandler).sendSignal(withState(State.STARTED), any(), any());
    Mockito.verify(exportSignalHandler, Mockito.never())
        .sendSignal(withState(State.ENDED), any(), any());
    Mockito.verify(importSignalHandler, Mockito.never())
        .sendSignal(withState(State.ENDED), any(), any());
  }

  @Test
  public void copyFailsWithAKnownReason_thenTheStoreWriteThrows_optedInHandlerStillGetsIt()
      throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new DestinationMemoryFullException("The destination is full", null))
        .when(copier)
        .copy(any(), any(), any(), any());
    Mockito.doThrow(new IllegalStateException("store bug"))
        .when(jobStore)
        .addFailureReasonToJob(any(), any());

    assertThrows(
        IllegalStateException.class,
        () -> jobProcessor(Mockito.mock(JobHooks.class), transferSignals(true)).processJob());

    assertEquals(
        FailureReasons.DESTINATION_FULL, endTo(importSignalHandler).jobStatus().failureReason());
  }

  @Test
  public void copyFailsWithoutAReason_endHasNoFailureReason() throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new CopyException("The copy failed", new Exception()))
        .when(copier)
        .copy(any(), any(), any(), any());

    jobProcessor(Mockito.mock(JobHooks.class), transferSignals(true)).processJob();

    assertNull(endTo(importSignalHandler).jobStatus().failureReason());
  }

  @Test
  public void copyFailsWithAKnownReason_telemetryOff_noHandlerGetsIt() throws Exception {
    initJobMetadata();
    optInImportHandlerToTelemetry();
    Mockito.doThrow(new DestinationMemoryFullException("The destination is full", null))
        .when(copier)
        .copy(any(), any(), any(), any());

    jobProcessor(Mockito.mock(JobHooks.class), transferSignals(false)).processJob();

    assertNull(endTo(importSignalHandler).jobStatus().failureReason());
    assertNull(endTo(exportSignalHandler).jobStatus().failureReason());
  }

  private TransferSignals transferSignals(boolean telemetryEnabled) {
    return transferSignals(telemetryEnabled, TransferSignals.CANCEL_END_TIMEOUT);
  }

  private TransferSignals transferSignals(boolean telemetryEnabled, Duration cancelEndTimeout) {
    return new TransferSignals(
        exportSignalHandlerProvider,
        importSignalHandlerProvider,
        true,
        telemetryEnabled,
        Duration.ofHours(1),
        Optional.empty(),
        cancelEndTimeout,
        Mockito.mock(Monitor.class),
        Clock.systemUTC());
  }

  private void optInImportHandlerToTelemetry() {
    Mockito.when(copier.getTelemetryCounters())
        .thenReturn(Optional.of(Mockito.mock(TelemetryCounters.class)));
    Mockito.when(importSignalHandler.supportsTelemetry()).thenReturn(true);
  }

  private JobProcessor jobProcessor(JobHooks hooks, TransferSignals signals) {
    return new JobProcessor(
        jobStore,
        hooks,
        objectMapper,
        copier,
        decryptionService,
        signals,
        Mockito.mock(Monitor.class),
        Mockito.mock(DtpInternalMetricRecorder.class));
  }

  /** Returns the one End signal that {@code handler} got. */
  private static SignalRequest endTo(SignalHandler handler) throws Exception {
    ArgumentCaptor<SignalRequest> requests = ArgumentCaptor.forClass(SignalRequest.class);
    Mockito.verify(handler, Mockito.atLeastOnce()).sendSignal(requests.capture(), any(), any());
    List<SignalRequest> ends =
        requests.getAllValues().stream()
            .filter(request -> request.jobStatus().state() == State.ENDED)
            .collect(Collectors.toList());
    assertEquals(1, ends.size());
    return ends.get(0);
  }

  private void initJobMetadata() {
    JobMetadata.init(
        jobId, "".getBytes(), DataVertical.BLOBS, "", "", Stopwatch.createUnstarted());
  }

  private static SignalRequest withState(State state) {
    return argThat(request -> request != null && request.jobStatus().state() == state);
  }
}
