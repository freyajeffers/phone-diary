/*
 * The page half of `verify.html`: read a bundle the parent dropped on it, hand it to
 * `PDVerify` and `PDPosture`, and render the result with `textContent` and nothing else.
 *
 * Deliberately dumb. Every rule lives in `verify_core.js` (the bundle's own rules) and
 * `verify_posture.js` (the monitor's checkpoint-level classification), which the Node
 * test runs directly against the same fixtures this page runs in a browser — so a
 * rendering change cannot quietly change a verdict, and a verdict change cannot hide
 * in the DOM code.
 *
 * There is no `innerHTML` here, and a test asserts that: a bundle is untrusted input,
 * and a verifier that builds markup out of it is a verifier that can be made to run an
 * attacker's script on the parent's machine while telling the parent the record is
 * intact.
 *
 * The page is meant to be served from the parent's own host, or opened from a folder
 * over file://. It never contacts the diary host: the CSP allows no network source at
 * all, and the only bytes it reads are the files the parent chooses.
 */
(function (root) {
  "use strict";

  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function formatDerived(derived) {
    var rows = [
      ["Witness checkpoints verified", derived.checkpoints + " (#" + derived.lowest_checkpoint_seq + "–#" + derived.highest_checkpoint_seq + ")"],
      ["Anchored in the public transparency log", derived.anchored_checkpoints],
      ["Devices", derived.devices],
      ["Sync proofs verified", derived.proofs],
      ["Event rows verified", derived.events],
      ["First observed (UTC)", derived.first_observed_at || "—"],
      ["Last observed (UTC)", derived.last_observed_at || "—"],
      ["Events dropped for queue overflow", derived.evicted_events],
      ["Events with an unanchored clock", derived.unanchored_clock_events]
    ];
    return rows;
  }

  function renderQr(container, url) {
    if (!root.PDQr || !url) return;
    var matrix;
    try {
      matrix = root.PDQr.qrMatrix(url);
    } catch (error) {
      container.textContent = "The public log entry could not be drawn as a square: " + url;
      return;
    }
    var span = matrix.size + root.PDQr.QUIET_ZONE * 2;
    var svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 " + span + " " + span);
    svg.setAttribute("role", "img");
    svg.setAttribute("aria-label", "QR square for the public log entry at index " + matrix.size);
    var path = document.createElementNS("http://www.w3.org/2000/svg", "path");
    var runs = [];
    for (var row = 0; row < matrix.size; row += 1) {
      var column = 0;
      while (column < matrix.size) {
        if (!matrix.modules[row][column]) {
          column += 1;
          continue;
        }
        var start = column;
        while (column < matrix.size && matrix.modules[row][column]) column += 1;
        var width = column - start;
        // The quiet zone is part of the symbol: a scanner needs the pale margin to find it.
        runs.push("M" + (start + root.PDQr.QUIET_ZONE) + " " + (row + root.PDQr.QUIET_ZONE) + "h" + width + "v1h-" + width + "z");
      }
    }
    path.setAttribute("d", runs.join(""));
    svg.appendChild(path);
    container.replaceChildren(svg);
    var link = el("p", "meta", url);
    container.appendChild(link);
  }

  function findingList(findings) {
    var list = el("ul", "findings");
    if (findings.length) {
      findings.forEach(function (finding) {
        var item = el("li");
        item.appendChild(el("strong", null, finding.code));
        item.appendChild(document.createTextNode(" — " + (finding.sentence || finding.code)));
        if (finding.detail) item.appendChild(el("span", "meta", " " + finding.detail));
        list.appendChild(item);
      });
    } else {
      list.appendChild(el("li", null, "No findings."));
    }
    return list;
  }

  function renderPosture(container, postureResult) {
    var box = el("section");
    box.appendChild(el("h2", null, "Witness monitor classification (recomputed here)"));
    box.appendChild(
      el(
        "p",
        "verdict " + (postureResult.exit_code === 0 ? "ok" : "bad"),
        postureResult.severity + " — exit " + postureResult.exit_code
      )
    );
    box.appendChild(
      el(
        "p",
        "meta",
        postureResult.severity === "GREEN"
          ? "No RED or AMBER condition was found in the rows a bundle can decide."
          : postureResult.exit_code === 3
            ? "The classification could not run: a checkpoint in this bundle is not a checkpoint."
            : "The rows below name what the monitor would have raised for this evidence."
      )
    );

    var table = el("table");
    var head = el("tr");
    head.appendChild(el("th", null, "Check"));
    head.appendChild(el("th", null, "Severity"));
    head.appendChild(el("th", null, "Result"));
    table.appendChild(head);
    postureResult.checks.forEach(function (check) {
      var row = el("tr");
      row.appendChild(el("td", null, check.code));
      row.appendChild(el("td", null, check.severity));
      row.appendChild(el("td", null, check.status === "pass" ? "pass" : check.status === "fail" ? "FAIL" : "not checked"));
      table.appendChild(row);
      if (check.detail) {
        var detailRow = el("tr");
        var cell = el("td", "meta", check.detail);
        cell.setAttribute("colspan", "3");
        detailRow.appendChild(cell);
        table.appendChild(detailRow);
      }
    });
    box.appendChild(table);
    box.appendChild(findingList(postureResult.alerts));

    box.appendChild(el("h3", null, "What this page cannot decide from a bundle"));
    var uncovered = el("ul", "meta");
    postureResult.not_checked.forEach(function (item) {
      uncovered.appendChild(el("li", null, item.rows + " — " + item.reason));
    });
    box.appendChild(uncovered);
    container.appendChild(box);
  }

  function render(documentRoot, result, sourceName, postureResult) {
    var derived = result.derived;
    var verdict = el(
      "p",
      "verdict " + (result.ok ? "ok" : "bad"),
      result.ok ? "VERIFIED — this record has not been altered since it was captured." : "NOT VERIFIED"
    );
    documentRoot.replaceChildren();

    documentRoot.appendChild(el("h2", null, sourceName));
    documentRoot.appendChild(verdict);
    documentRoot.appendChild(
      el(
        "p",
        "meta",
        result.ok
          ? "Every check passed: the chain links, the public log entries verify offline, and " +
            "every row hashes to the value the witness recorded."
          : "One or more checks failed. The findings below name which ones; the record should not be " +
            "relied on until they are explained."
      )
    );

    documentRoot.appendChild(findingList(result.findings));

    var table = el("table");
    var head = el("tr");
    head.appendChild(el("th", null, "Measure"));
    head.appendChild(el("th", "num", "Value"));
    table.appendChild(head);
    formatDerived(derived).forEach(function (pair) {
      var row = el("tr");
      row.appendChild(el("td", null, pair[0]));
      row.appendChild(el("td", "num", pair[1]));
      table.appendChild(row);
    });
    documentRoot.appendChild(el("h3", null, "What the record contains"));
    documentRoot.appendChild(table);

    var days = Object.keys(derived.daily_event_counts).sort();
    if (days.length) {
      documentRoot.appendChild(el("h3", null, "Rows per day (recounted from the exported rows)"));
      var dayTable = el("table");
      days.forEach(function (day) {
        var row = el("tr");
        row.appendChild(el("td", null, day));
        row.appendChild(el("td", "num", derived.daily_event_counts[day]));
        dayTable.appendChild(row);
      });
      documentRoot.appendChild(dayTable);
    }

    if (postureResult) renderPosture(documentRoot, postureResult);

    var qr = el("div", "qr");
    if (derived.rekor_log_indexes && derived.rekor_log_indexes.length) {
      var newest = Math.max.apply(null, derived.rekor_log_indexes);
      renderQr(qr, "https://search.sigstore.dev/?logIndex=" + newest);
    }
    documentRoot.appendChild(qr);
  }

  function wire() {
    if (typeof document === "undefined") return;
    var target = document.getElementById("pd-result");
    var status = document.getElementById("pd-status");
    var input = document.getElementById("pd-file");
    var drop = document.getElementById("pd-drop");
    var postureInput = document.getElementById("pd-posture-file");
    var postureDrop = document.getElementById("pd-posture-drop");
    var postureStatus = document.getElementById("pd-posture-status");
    if (!target || !input) return;

    var current = null;

    function classifyAndRender() {
      if (!current) return;
      var postureResult = root.PDPosture ? root.PDPosture.classify(current.bundle, { posture: current.posture }) : null;
      render(target, current.result, current.name, postureResult);
    }

    function handleFile(file) {
      if (!file) return;
      status.textContent = "Reading " + file.name + "…";
      var reader = new FileReader();
      reader.onerror = function () {
        status.textContent = "That file could not be read.";
      };
      reader.onload = function () {
        var data;
        try {
          data = JSON.parse(String(reader.result));
        } catch (error) {
          status.textContent = "That file is not a verification bundle (it is not JSON).";
          target.replaceChildren();
          return;
        }
        var result = root.PDVerify.verifyBundle(data, {});
        status.textContent = "";
        current = { bundle: data, result: result, name: file.name, posture: current ? current.posture : null };
        classifyAndRender();
      };
      reader.readAsText(file);
    }

    function handlePostureFile(file) {
      if (!file) return;
      postureStatus.textContent = "Reading " + file.name + "…";
      var reader = new FileReader();
      reader.onerror = function () {
        postureStatus.textContent = "That file could not be read.";
      };
      reader.onload = function () {
        var data;
        try {
          data = JSON.parse(String(reader.result));
        } catch (error) {
          postureStatus.textContent = "The posture record is not JSON.";
          return;
        }
        if (!data || typeof data !== "object" || data.v !== (root.PDPosture ? root.PDPosture.POSTURE_VERSION : 1)) {
          postureStatus.textContent = "That is not a posture record (it needs v = 1).";
          return;
        }
        postureStatus.textContent = "Posture loaded from " + file.name + ".";
        if (current) current.posture = data;
        classifyAndRender();
      };
      reader.readAsText(file);
    }

    input.addEventListener("change", function () {
      handleFile(input.files && input.files[0]);
    });
    if (postureInput) {
      postureInput.addEventListener("change", function () {
        handlePostureFile(postureInput.files && postureInput.files[0]);
      });
    }
    var printButton = document.getElementById("pd-print");
    if (printButton) {
      printButton.addEventListener("click", function () {
        root.print();
      });
    }
    function wireDrop(zone, handler) {
      if (!zone) return;
      ["dragenter", "dragover"].forEach(function (name) {
        zone.addEventListener(name, function (event) {
          event.preventDefault();
          zone.classList.add("over");
        });
      });
      ["dragleave", "drop"].forEach(function (name) {
        zone.addEventListener(name, function (event) {
          event.preventDefault();
          zone.classList.remove("over");
        });
      });
      zone.addEventListener("drop", function (event) {
        var transfer = event.dataTransfer;
        if (transfer && transfer.files && transfer.files.length) handler(transfer.files[0]);
      });
    }
    wireDrop(drop, handleFile);
    wireDrop(postureDrop, handlePostureFile);
  }

  if (typeof document !== "undefined") {
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", wire);
    } else {
      wire();
    }
  }

  root.PDVerifyPage = { render: render, formatDerived: formatDerived };
})(typeof globalThis !== "undefined" ? globalThis : this);
