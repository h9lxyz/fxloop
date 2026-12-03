// Conditional Popover API polyfill only when native support is missing
if (!Object.hasOwn(HTMLElement.prototype, "popover")) {
  import("https://unpkg.com/@oddbird/popover-polyfill@latest/dist/popover.min.js").catch(() => {});
}

// 1. Optional Theme Toggle (defaults strictly to light)
function initThemeToggle() {
  const root = document.documentElement;
  const toggleBtn = document.getElementById("theme-toggle");
  if (!toggleBtn) return;

  const applyTheme = (theme) => {
    const isDark = theme === "dark";
    if (isDark) {
      root.setAttribute("data-theme", "dark");
    } else {
      root.removeAttribute("data-theme");
    }
    toggleBtn.setAttribute("aria-pressed", String(isDark));
    toggleBtn.setAttribute("aria-label", isDark ? "Switch to light mode" : "Switch to dark mode");
  };

  let saved = null;
  try {
    saved = localStorage.getItem("fxloop-theme");
  } catch {
    saved = null;
  }
  applyTheme(saved === "dark" ? "dark" : "light");

  toggleBtn.addEventListener("click", () => {
    const next = root.getAttribute("data-theme") === "dark" ? "light" : "dark";
    applyTheme(next);
    try {
      localStorage.setItem("fxloop-theme", next);
    } catch {
      // Ignore storage failures
    }
  });
}

// 2. Responsive Navbar (modern-web-guidance: navbar)
function initResponsiveNavbar() {
  const header = document.querySelector(".site-header");
  const inner = header?.querySelector(".header-inner");
  const menu = document.getElementById("site-menu");
  if (!header || !inner || !menu) return;

  let lastNarrowWidth = 0;
  let rafId = 0;

  const updateLayout = () => {
    const wasOpen = menu.matches(":popover-open, .\\:popover-open");
    header.classList.add("is-measuring", "is-wide");
    menu.removeAttribute("popover");

    const fitsWide = inner.scrollWidth <= inner.clientWidth;

    if (fitsWide) {
      header.classList.add("is-wide");
      menu.removeAttribute("popover");
    } else {
      header.classList.remove("is-wide");
      menu.setAttribute("popover", "auto");
      lastNarrowWidth = header.clientWidth;
      if (wasOpen && typeof menu.showPopover === "function") {
        try {
          menu.showPopover();
        } catch {
          // Ignore if polyfill has not finished upgrading
        }
      }
    }

    cancelAnimationFrame(rafId);
    rafId = requestAnimationFrame(() => {
      header.classList.remove("is-measuring");
    });
  };

  const observer = new ResizeObserver(() => {
    const isWide = header.classList.contains("is-wide");
    if (isWide || header.clientWidth > lastNarrowWidth) {
      updateLayout();
    }
  });

  observer.observe(header);
  observer.observe(menu);
  updateLayout();

  // Close mobile popover when navigating to an in-page section
  menu.addEventListener("click", (event) => {
    const link = event.target.closest("a[href^='#']");
    if (link && menu.hasAttribute("popover") && typeof menu.hidePopover === "function") {
      try {
        menu.hidePopover();
      } catch {
        // Ignore
      }
    }
  });
}

// 3. Quick-install pill toggle + Copy buttons
function initCopyAndQuickCommands() {
  const cmdEl = document.getElementById("hero-quick-cmd");
  const copyBtn = document.getElementById("hero-copy-btn");
  const pills = Array.from(document.querySelectorAll(".mode-pill[data-cmd]"));

  for (const pill of pills) {
    pill.addEventListener("click", () => {
      for (const p of pills) {
        p.setAttribute("aria-pressed", String(p === pill));
      }
      if (cmdEl) cmdEl.textContent = pill.dataset.cmd || "";
      if (copyBtn) copyBtn.dataset.copyTarget = "";
    });
  }

  document.addEventListener("click", async (event) => {
    const btn = event.target.closest("[data-copy-source]");
    if (!btn) return;
    const sourceSelector = btn.getAttribute("data-copy-source");
    const target = sourceSelector ? document.querySelector(sourceSelector) : null;
    const text = target ? target.textContent.trim() : "";
    if (!text) return;

    const originalText = btn.textContent;
    try {
      await navigator.clipboard.writeText(text);
      btn.textContent = "Copied";
    } catch {
      btn.textContent = "Copy manually";
    }
    setTimeout(() => {
      btn.textContent = originalText;
    }, 1800);
  });
}

// 4. Accessible Tabs + beforematch + scroll fade fallback (modern-web-guidance: tabs)
function initTabs() {
  const tabContainers = document.querySelectorAll(".tabs");

  for (const container of tabContainers) {
    const tablist = container.querySelector('[role="tablist"]');
    const tabs = Array.from(container.querySelectorAll('[role="tab"]'));
    const panels = Array.from(container.querySelectorAll('[role="tabpanel"]'));
    if (!tablist || tabs.length === 0 || panels.length === 0) continue;

    const selectTab = (selectedTab, { moveFocus = false, scroll = true } = {}) => {
      for (const tab of tabs) {
        const isSelected = tab === selectedTab;
        tab.setAttribute("aria-selected", String(isSelected));
        tab.toggleAttribute("focusgroupstart", isSelected);
        if (!Object.hasOwn(HTMLElement.prototype, "focusGroup")) {
          tab.tabIndex = isSelected ? 0 : -1;
        }
      }

      for (const panel of panels) {
        const match = panel.getAttribute("aria-labelledby") === selectedTab.id;
        panel.hidden = match ? false : "until-found";
        if (match) {
          panel.setAttribute("tabindex", "0");
        } else {
          panel.removeAttribute("tabindex");
        }
      }

      if (scroll && tablist.scrollWidth > tablist.clientWidth && typeof selectedTab.scrollIntoView === "function") {
        try {
          selectedTab.scrollIntoView({ block: "nearest", inline: "nearest", container: "nearest" });
        } catch {
          selectedTab.scrollIntoView({ block: "nearest", inline: "nearest" });
        }
      }

      if (moveFocus) {
        selectedTab.focus();
      }
    };

    // Initial tab state sync without scrolling the page
    const initialTab = tabs.find((t) => t.getAttribute("aria-selected") === "true") || tabs[0];
    selectTab(initialTab, { scroll: false });

    for (const tab of tabs) {
      tab.addEventListener("click", () => selectTab(tab));

      // Selection follows focus
      tab.addEventListener("focus", () => {
        if (tab.getAttribute("aria-selected") !== "true") {
          selectTab(tab);
        }
      });

      // Fallback arrow-key support when native focusgroup is unavailable
      tab.addEventListener("keydown", (event) => {
        if (Object.hasOwn(HTMLElement.prototype, "focusGroup")) return;
        const idx = tabs.indexOf(tab);
        let nextIdx = -1;
        if (event.key === "ArrowRight") nextIdx = (idx + 1) % tabs.length;
        else if (event.key === "ArrowLeft") nextIdx = (idx - 1 + tabs.length) % tabs.length;
        else if (event.key === "Home") nextIdx = 0;
        else if (event.key === "End") nextIdx = tabs.length - 1;

        if (nextIdx !== -1) {
          event.preventDefault();
          selectTab(tabs[nextIdx], { moveFocus: true });
        }
      });
    }

    // Reveal matched hidden tabpanel on browser Find-in-Page
    container.addEventListener("beforematch", (event) => {
      const panel = event.target.closest('[role="tabpanel"]');
      if (!panel) return;
      const tabId = panel.getAttribute("aria-labelledby");
      const matchingTab = tabs.find((t) => t.id === tabId);
      if (matchingTab) {
        selectTab(matchingTab);
      }
    });

    // Scroll fade fallback when scroll-driven animations are unsupported
    if (!CSS.supports("animation-timeline", "scroll()")) {
      const startSentinel = document.createElement("span");
      const endSentinel = document.createElement("span");
      for (const sentinel of [startSentinel, endSentinel]) {
        sentinel.setAttribute("aria-hidden", "true");
        sentinel.style.cssText = "min-inline-size: 1px; min-block-size: 1px; flex: none;";
      }
      tablist.prepend(startSentinel);
      tablist.append(endSentinel);

      const io = new IntersectionObserver(
        (entries) => {
          for (const { target, isIntersecting } of entries) {
            tablist.classList.toggle(target === startSentinel ? "more-start" : "more-end", !isIntersecting);
          }
        },
        { root: tablist, threshold: 0.99 }
      );
      io.observe(startSentinel);
      io.observe(endSentinel);
    }
  }
}

// 5. Tool Reference Search, Filtering & Accordion Expand/Collapse All
function initToolsExplorer() {
  const accordion = document.getElementById("tools-accordion");
  if (!accordion) return;

  const items = Array.from(accordion.querySelectorAll("details.tool-item"));
  const searchInput = document.getElementById("tools-search");
  const categoryContainer = document.getElementById("tools-category-filters");
  const kindContainer = document.getElementById("tools-kind-filters");
  const countOutput = document.getElementById("tools-count");
  const emptyState = document.getElementById("tools-empty");
  const resetBtn = document.getElementById("tools-reset-btn");
  const toggleAllBtn = document.querySelector('[command="--toggle-all"][commandfor="tools-accordion"]');

  let activeCategory = "all";
  let activeKind = "all";
  let searchTerm = "";

  const visibleItems = () => items.filter((item) => !item.hidden);

  const syncToggleAllState = () => {
    if (!toggleAllBtn) return;
    const vis = visibleItems();
    const allOpen = vis.length > 0 && vis.every((details) => details.open);
    toggleAllBtn.setAttribute("aria-expanded", String(allOpen));
  };

  const applyFilters = () => {
    const q = searchTerm.trim().toLowerCase();
    let shown = 0;

    for (const item of items) {
      const catMatch = activeCategory === "all" || item.dataset.category === activeCategory;
      const kindMatch = activeKind === "all" || item.dataset.kind === activeKind;
      const textMatch = !q || (item.dataset.search || "").includes(q);
      const match = catMatch && kindMatch && textMatch;
      item.hidden = !match;
      if (match) shown++;
    }

    if (countOutput) {
      countOutput.textContent = `Showing ${shown} of ${items.length} tools`;
    }
    if (emptyState) {
      emptyState.hidden = shown > 0;
    }
    syncToggleAllState();
  };

  if (searchInput) {
    searchInput.addEventListener("input", () => {
      searchTerm = searchInput.value;
      applyFilters();
    });
  }

  if (categoryContainer) {
    categoryContainer.addEventListener("click", (event) => {
      const chip = event.target.closest("[data-category-filter]");
      if (!chip) return;
      activeCategory = chip.dataset.categoryFilter || "all";
      for (const btn of categoryContainer.querySelectorAll("[data-category-filter]")) {
        const active = btn === chip;
        btn.classList.toggle("is-active", active);
        btn.setAttribute("aria-pressed", String(active));
      }
      applyFilters();
    });
  }

  if (kindContainer) {
    kindContainer.addEventListener("click", (event) => {
      const chip = event.target.closest("[data-kind-filter]");
      if (!chip) return;
      activeKind = chip.dataset.kindFilter || "all";
      for (const btn of kindContainer.querySelectorAll("[data-kind-filter]")) {
        const active = btn === chip;
        btn.classList.toggle("is-active", active);
        btn.setAttribute("aria-pressed", String(active));
      }
      applyFilters();
    });
  }

  if (resetBtn) {
    resetBtn.addEventListener("click", () => {
      activeCategory = "all";
      activeKind = "all";
      searchTerm = "";
      if (searchInput) searchInput.value = "";
      for (const btn of document.querySelectorAll("[data-category-filter]")) {
        const isAll = btn.dataset.categoryFilter === "all";
        btn.classList.toggle("is-active", isAll);
        btn.setAttribute("aria-pressed", String(isAll));
      }
      for (const btn of document.querySelectorAll("[data-kind-filter]")) {
        const isAll = btn.dataset.kindFilter === "all";
        btn.classList.toggle("is-active", isAll);
        btn.setAttribute("aria-pressed", String(isAll));
      }
      applyFilters();
    });
  }

  const runToggleAll = (sourceBtn) => {
    const expand = sourceBtn.getAttribute("aria-expanded") !== "true";
    for (const details of visibleItems()) {
      details.open = expand;
    }
    syncToggleAllState();
  };

  // Native Invoker command handler (modern-web-guidance: accordion)
  document.addEventListener(
    "command",
    (event) => {
      if (event.command !== "--toggle-all" || event.target !== accordion) return;
      runToggleAll(event.source);
    },
    { capture: true }
  );

  // Fallback for browsers without Invoker Commands
  if (toggleAllBtn && !Object.hasOwn(HTMLButtonElement.prototype, "commandForElement")) {
    toggleAllBtn.addEventListener("click", () => runToggleAll(toggleAllBtn));
  }

  // Keep Expand/Collapse All aria-expanded synchronized on individual toggles
  document.addEventListener(
    "toggle",
    (event) => {
      if (event.target instanceof HTMLDetailsElement && event.target.parentElement === accordion) {
        syncToggleAllState();
      }
    },
    { capture: true }
  );

  // Open deep-linked tool, skill, or node-target reference from URL fragment
  const openDeepLinkedDetails = () => {
    const rawHash = window.location.hash.replace(/^#/, "");
    if (!rawHash) return;
    const candidate =
      document.getElementById(rawHash) ||
      document.getElementById(`tool-${rawHash}`) ||
      document.getElementById(`skill-${rawHash}`);
    if (candidate instanceof HTMLDetailsElement) {
      if (candidate.hidden) {
        activeCategory = "all";
        activeKind = "all";
        searchTerm = "";
        if (searchInput) searchInput.value = "";
        applyFilters();
      }
      candidate.open = true;
      candidate.scrollIntoView({ block: "center" });
    }
  };

  window.addEventListener("hashchange", openDeepLinkedDetails);
  applyFilters();
  openDeepLinkedDetails();
}

// 6. Video Hover/Focus Preview (only play on hover/focus or inside click lightbox)
function initVideoPreviews() {
  const videoContainers = Array.from(document.querySelectorAll(".is-video"));
  const canHover = window.matchMedia("(hover: hover)");
  const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");

  for (const container of videoContainers) {
    const trigger = container.querySelector(".media-trigger");
    const video = trigger?.querySelector("video");
    const badge = trigger?.querySelector(".media-type-badge");
    if (!trigger || !video) continue;

    const defaultBadge = badge ? badge.textContent : "Demo Video";

    const startPlay = () => {
      container.classList.add("is-playing");
      if (badge) badge.textContent = "Playing";
      video.play().catch(() => {});
    };

    const stopPlay = () => {
      video.pause();
      container.classList.remove("is-playing");
      if (badge) badge.textContent = defaultBadge;
    };

    trigger.addEventListener("pointerenter", (event) => {
      if (!canHover.matches || event.pointerType === "touch" || reducedMotion.matches) return;
      startPlay();
    });

    trigger.addEventListener("pointerleave", () => {
      stopPlay();
    });

    trigger.addEventListener("focusin", () => {
      if (reducedMotion.matches) return;
      startPlay();
    });

    trigger.addEventListener("focusout", () => {
      stopPlay();
    });
  }
}

// 7. Media Lightbox <dialog> (modern-web-guidance: html)
function initMediaLightbox() {
  const dialog = document.getElementById("media-lightbox");
  const titleEl = document.getElementById("lightbox-title");
  const imgEl = document.getElementById("lightbox-img");
  const videoEl = document.getElementById("lightbox-video");
  const captionEl = document.getElementById("lightbox-caption");
  if (!dialog || !titleEl || !imgEl || !videoEl || !captionEl) return;

  const blankImg = imgEl.getAttribute("src") || "";

  document.addEventListener("click", (event) => {
    const trigger = event.target.closest(".media-trigger");
    if (!trigger) return;

    const thumbVideo = trigger.querySelector("video");
    const thumbImg = trigger.querySelector("img");
    if (!thumbVideo && !thumbImg) return;

    titleEl.textContent = trigger.dataset.title || thumbImg?.alt || "Preview";
    captionEl.textContent = trigger.dataset.caption || "";

    if (thumbVideo) {
      imgEl.hidden = true;
      imgEl.src = blankImg;

      videoEl.replaceChildren();
      for (const srcEl of thumbVideo.querySelectorAll("source")) {
        const clone = document.createElement("source");
        clone.src = srcEl.getAttribute("src") || "";
        clone.type = srcEl.getAttribute("type") || "";
        videoEl.append(clone);
      }
      videoEl.poster = thumbVideo.getAttribute("poster") || "";
      videoEl.width = thumbVideo.width || 960;
      videoEl.height = thumbVideo.height || 600;
      videoEl.hidden = false;
      videoEl.load();
      dialog.showModal();
      videoEl.play().catch(() => {});
    } else if (thumbImg) {
      videoEl.pause();
      videoEl.replaceChildren();
      videoEl.hidden = true;

      imgEl.src = thumbImg.currentSrc || thumbImg.src;
      imgEl.alt = thumbImg.alt;
      imgEl.width = thumbImg.naturalWidth || thumbImg.width;
      imgEl.height = thumbImg.naturalHeight || thumbImg.height;
      imgEl.hidden = false;
      dialog.showModal();
    }
  });

  dialog.addEventListener("close", () => {
    videoEl.pause();
    videoEl.replaceChildren();
    videoEl.removeAttribute("poster");
    videoEl.load();
    videoEl.hidden = true;
    imgEl.src = blankImg;
    imgEl.hidden = true;
  });

  // Fallback light-dismiss only if closedby="any" is unsupported
  if (!("closedBy" in HTMLDialogElement.prototype)) {
    dialog.addEventListener("click", (event) => {
      if (event.target === dialog) {
        dialog.close();
      }
    });
  }
}

initThemeToggle();
initResponsiveNavbar();
initCopyAndQuickCommands();
initTabs();
initToolsExplorer();
initVideoPreviews();
initMediaLightbox();
