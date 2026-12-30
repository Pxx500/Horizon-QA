package com.gtnewhorizons.horizonqa.live;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.inspect.SyncedState;

/** Operations that require the integrated client thread, even outside a running test. */
public interface LiveClient {

    CompletableFuture<JsonObject> inspectGui();

    CompletableFuture<JsonObject> compare(CellInspector target, SyncedState before, SyncedState after);

    CompletableFuture<Void> handoff();
}
