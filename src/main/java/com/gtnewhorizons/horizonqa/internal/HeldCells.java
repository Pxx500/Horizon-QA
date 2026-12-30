package com.gtnewhorizons.horizonqa.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.github.bsideup.jabel.Desugar;

/** Coordinates and diagnostic paths that can outlive the run's overlay class loader. */
@Desugar
public record HeldCells(List<TestCell> cells, Map<String, String> failureSnapshots) {

    public HeldCells {
        cells = Collections.unmodifiableList(new ArrayList<>(cells));
        failureSnapshots = Collections.unmodifiableMap(new LinkedHashMap<>(failureSnapshots));
    }
}
