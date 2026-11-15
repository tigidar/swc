package core.windows

/**
 * Scene layer a window is drawn in, bottom to top: normal
 * windows, keep-on-top windows (awesome `c.ontop`), fullscreen windows.
 * All three sit below the layer-shell TOP/OVERLAY layers and the lock.
 */
enum StackLayer:
  case Normal, OnTop, Fullscreen
