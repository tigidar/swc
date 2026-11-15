package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Helpers.*

import core.input.{InputEvent, KeyboardConfig, KeyboardId, KeySym, Modifiers, PointerConfig}
import core.state.{EventHandler, InputHandler, KeyboardHandler}
import kyo.Frame

import Server.*
import Log.logLine
import Listeners.listen
import Effects.executeEffect

private[compositor] object InputDevices:

  /** `virtual`: a `zwp_virtual_keyboard_v1` keyboard, whose client sets its own keymap. */
  private class KbCtx(val kb: Ptr[WlrKeyboard], val virtual: Boolean) extends AnyRef

  /** Context of a pointer device's destroy listener. */
  private class PointerCtx(val device: Ptr[WlrInputDevice]) extends AnyRef

  // ── Input handling ──────────────────────────────────────────────────

  val onNewInput: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      addDevice(data.asInstanceOf[Ptr[WlrInputDevice]], virtual = false)

  /** `zwp_virtual_keyboard_v1` (wtype), only under SWC_VIRTUAL_INPUT=1. */
  val onNewVirtualKeyboard: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      addDevice(helper_virtual_keyboard_get_device(data), virtual = true)

  /** `zwlr_virtual_pointer_v1` (wlrctl pointer), only under SWC_VIRTUAL_INPUT=1. */
  val onNewVirtualPointer: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      addDevice(helper_virtual_pointer_event_get_device(data), virtual = true)

  /** Seat capability bits: [[KeyboardHandler.seatCapabilities]] over the live keyboard list. */
  def seatCapabilities: UInt =
    KeyboardHandler.seatCapabilities(keyboards.nonEmpty, virtualInput).toUInt

  private def addDevice(device: Ptr[WlrInputDevice], virtual: Boolean): Unit =
    val devType = helper_input_device_get_type(device)

    val virtualFlag: CInt = if virtual then 1 else 0
    stdio.fprintf(stdio.stderr, c"[compositor] new input device type=%d virtual=%d\n", devType, virtualFlag)

    if devType == 0 then
      val kb = helper_keyboard_from_input_device(device)
      stdio.fprintf(stdio.stderr, c"[compositor] new keyboard registered: kb=%p (total=%d)\n", kb, (keyboards.size + 1))
      applyKeyboardConfig(kb, virtual, atAdd = true)
      val kbCtx = KbCtx(kb, virtual)
      val kbListeners =
        listen(helper_keyboard_get_key(kb), onKeyboardKey, kbCtx) ::
        listen(helper_keyboard_get_modifiers(kb), onKeyboardModifiers) ::
        // A virtual keyboard dies with its client, a physical one on
        // libinput hot-unplug; wlr_keyboard_finish asserts its key/modifiers
        // signals have no listeners left, and a stale entry here would be a
        // use-after-free in shutdown().
        List(listen(helper_input_device_get_destroy(device), onKeyboardDestroy, kbCtx))
      // Register before dispatch so SetActiveKeyboard effect can resolve the kb pointer.
      keyboards = (kb, kbListeners) :: keyboards
      val kid = KeyboardId(kb.toLong.toHexString)
      val (ns, effs, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.KeyboardAdded(kid))
      )
      commitState(ns)
      effs.foreach(executeEffect)
      // focusWindow sends wl_keyboard.enter only with a keyboard; a window
      // focused while there was none gets its enter now.
      if virtual && !wm.locked && helper_seat_keyboard_get_focused_surface(seat) == null then
        lastActivatedId.flatMap(ptrMap.get).foreach { toplevel =>
          helper_seat_keyboard_notify_enter(seat, helper_xdg_toplevel_get_surface(toplevel), kb)
        }

    else if devType == 1 then
      val touchpad = helper_input_device_is_touchpad(device) != 0
      val touchpadFlag: CInt = if touchpad then 1 else 0
      stdio.fprintf(stdio.stderr, c"[compositor] new pointer: touchpad=%d\n", touchpadFlag)
      // wlr_cursor detaches a device itself when it is destroyed.
      helper_cursor_attach_input_device(cursor, device)
      applyPointerConfig(device, touchpad)
      pointers = (device, listen(helper_input_device_get_destroy(device), onPointerDestroy, PointerCtx(device))) :: pointers

    helper_seat_set_capabilities(seat, seatCapabilities)

  /**
   * `config.pointer` onto one libinput pointer device — natural
   * scroll (always applied), acceleration profile/speed,
   * left-handed, and (touchpad only, by libinput's own device support, not
   * `touchpad`) tap-to-click and disable-while-typing. A field the config
   * does not set is left at libinput's own device default; a field the
   * device does not support is skipped. Logged once per device, at add and
   * at `reload-config`.
   */
  private def applyPointerConfig(device: Ptr[WlrInputDevice], touchpad: Boolean): Unit =
    val c       = config.pointer
    val natural = PointerConfig.naturalScrollFor(touchpad, c)
    // Typed CInt vals on purpose: an inline `if b then 1 else 0` handed to
    // an extern types as the union `1 | 0`, and nscplugin 0.5.12 dies with
    // `MatchError: OrType(ConstantType(1), ConstantType(0))` in genExternType.
    val naturalFlag: CInt = if natural then 1 else 0
    val accelProfileFlag: CInt = c.accelProfile match
      case Some("flat") => 1
      case Some(_)      => 0 // "adaptive"
      case None         => -1
    val accelSpeedSetFlag: CInt = if c.accelSpeed.isDefined then 1 else 0
    val accelSpeedVal: CDouble  = c.accelSpeed.getOrElse(0.0)
    val leftHandedFlag: CInt = c.leftHanded.fold(-1)(b => if b then 1 else 0)
    val tappingFlag: CInt    = c.tapping.fold(-1)(b => if b then 1 else 0)
    val dwtFlag: CInt        = c.disableWhileTyping.fold(-1)(b => if b then 1 else 0)
    val supported = helper_configure_pointer(
      device, naturalFlag, accelProfileFlag, accelSpeedSetFlag, accelSpeedVal, leftHandedFlag, tappingFlag, dwtFlag)
    val name = fromCString(helper_input_device_get_name(device))
    logLine(PointerConfig.deviceLogLine(name, touchpad, natural, c, supported))

  /** `reload-config` re-applies `config.pointer` to every tracked pointer. */
  def reapplyPointerConfig(): Unit =
    pointers.foreach { (device, _) =>
      val touchpad = helper_input_device_is_touchpad(device) != 0
      applyPointerConfig(device, touchpad)
    }

  private val onPointerDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _: Ptr[Byte]) =>
      val device = Listeners.getContext[PointerCtx](listener).device
      pointers.find((d, _) => d == device).foreach((_, l) => Listeners.remove(l))
      pointers = pointers.filterNot((d, _) => d == device)

  /**
   * `config.keyboard` onto one keyboard — the keymap named by
   * `keyboard.xkb` (a physical keyboard only: a virtual one keeps the keymap
   * its client uploads) and `keyboard.repeat`. A keymap
   * libxkbcommon rejects leaves the keyboard on the `us` default at add, on
   * its previous keymap at a reload. `false` = the keymap was rejected.
   */
  private def applyKeyboardConfig(kb: Ptr[WlrKeyboard], virtual: Boolean, atAdd: Boolean): Boolean =
    val c = config.keyboard
    val applied =
      if virtual then
        logLine(KeyboardConfig.virtualLogLine(c))
        true
      else
        val set = Zone {
          helper_keyboard_set_keymap_names(kb, toCString(c.layout), toCString(c.variant), toCString(c.options))
        }
        if set != 0 then logLine(KeyboardConfig.logLine(c))
        else
          if atAdd then helper_keyboard_set_keymap(kb)
          logLine(KeyboardConfig.rejectedLine(c, if atAdd then "the us default" else "the previous keymap"))
        set != 0
    helper_keyboard_set_repeat_info(kb, c.repeatRate, c.repeatDelay)
    applied

  /** `reload-config` re-applies `config.keyboard` to every keyboard. `false` = a keyboard rejected the keymap. */
  def reapplyKeyboardConfig(): Boolean =
    keyboards.map { (kb, listeners) =>
      // The first listener is the key listener, whose context is the KbCtx.
      val virtual = listeners.headOption.exists(l => Listeners.getContext[KbCtx](l).virtual)
      applyKeyboardConfig(kb, virtual, atAdd = false)
    }.forall(identity)

  private val onKeyboardDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _: Ptr[Byte]) =>
      val kb = Listeners.getContext[KbCtx](listener).kb
      keyboards.find((k, _) => k == kb).foreach((_, ls) => ls.foreach(Listeners.remove))
      keyboards = keyboards.filterNot((k, _) => k == kb)
      stdio.fprintf(stdio.stderr, c"[compositor] keyboard gone: kb=%p (total=%d)\n", kb, keyboards.size)
      val (ns, effs, _) = EventHandler.run(config, wm)(
        InputHandler.handle(InputEvent.KeyboardRemoved(KeyboardId(kb.toLong.toHexString)))
      )
      commitState(ns)
      effs.foreach(executeEffect)
      helper_seat_set_capabilities(seat, seatCapabilities)

  // ── Keyboard handling ───────────────────────────────────────────────

  private val onKeyboardKey: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val keycode = helper_key_event_get_keycode(data)
      val state = helper_key_event_get_state(data)
      val time = helper_key_event_get_time_msec(data)
      val kb = Listeners.getContext[KbCtx](listener).kb
      val kid = KeyboardId(kb.toLong.toHexString)

      val realSyms = stackalloc[Ptr[UInt]]()
      val count = helper_keyboard_get_keysyms(kb, keycode, realSyms)
      val sym: UInt = if count > 0 then !(!realSyms) else 0.toUInt
      val rawSym: UInt = helper_keyboard_get_raw_keysym(kb, keycode)
      val modMask: UInt = helper_keyboard_get_modifier_mask(kb)

      val event: InputEvent =
        if state == 1 then
          InputEvent.KeyPress(
            kid,
            KeySym(sym.toInt),
            KeySym(rawSym.toInt),
            Modifiers.from(modMask.toInt),
            keycode.toInt,
            time.toLong
          )
        else
          InputEvent.KeyRelease(kid, keycode.toInt, time.toLong)

      // Launcher keys: InputHandler.handleKey feeds them to LauncherHandler
      // only when the launcher was open before this event; the
      // keysym → UTF-32 step needs XKB, so it is computed here, on demand.
      def launcherInput: Option[core.input.LauncherInput] =
        if count > 0 then
          core.input.LauncherInput.fromKeySym(KeySym(sym.toInt), helper_keysym_to_utf32(sym).toInt)
        else None

      val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handleKey(event, launcherInput))
      commitState(ns)
      effs.foreach(executeEffect)

  private val onKeyboardModifiers: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], data: Ptr[Byte]) =>
      val kb = data.asInstanceOf[Ptr[WlrKeyboard]]
      helper_seat_set_keyboard(seat, kb)
      helper_seat_keyboard_notify_modifiers(seat, kb)
      seatModifiers = helper_keyboard_get_modifier_mask(kb).toInt

  /** Modifier mask of the last keyboard whose modifiers changed: `Super`-drag. */
  var seatModifiers: Int = 0
