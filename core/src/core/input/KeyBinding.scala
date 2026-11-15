package core.input

/** A keyboard chord: a specific keysym combined with a modifier mask. */
case class KeyBinding(modifiers: Modifiers, keysym: KeySym)

/** The compositor action to take in response to a key event. */
sealed trait Action
case object SpawnTerminal  extends Action
case object CloseFocused   extends Action
case object ExitCompositor extends Action
/** No binding matched; the event should be forwarded to the focused client. */
case object Passthrough    extends Action

// Master-stack tiling layout controls (awesomewm convention)
case object IncreaseMasterRatio  extends Action
case object DecreaseMasterRatio  extends Action
case object IncreaseMasterCount  extends Action
case object DecreaseMasterCount  extends Action

// Cycle the active workspace's layout tile -> max -> floating (awesome awful.layout.inc(±1))
case object NextLayout extends Action
case object PrevLayout extends Action

// Multi-monitor: output focus (Super+F1..F5) and move-to-output (Super+Shift+F1..F5)
case class FocusOutput(index: Int)   extends Action
case class MoveToOutput(index: Int)  extends Action

// Focus the next/previous output in spatial order (awesome screen.focus_relative(±1))
case object FocusOutputNext extends Action
case object FocusOutputPrev extends Action

// Move the focused window to the next output in spatial order, focus follows (awesome c:move_to_screen())
case object MoveToNextOutput extends Action

// Window mode toggles
case object ToggleFloating  extends Action
case object ToggleFullscreen extends Action

// Focus cycling in the active workspace's window order (awesome focus.byidx(±1))
case object FocusNext extends Action
case object FocusPrev extends Action

// Swap the focused window with the next/previous one (awesome client.swap.byidx(±1))
case object SwapNext extends Action
case object SwapPrev extends Action

// Swap the focused window with the master (awesome c:swap(awful.client.getmaster()))
case object MoveToMaster extends Action

// Focus the previously focused window (awesome client.focus.history.previous())
case object FocusHistoryBack extends Action

// Minimize the focused window / restore the last minimized (awesome c.minimized, client.restore)
case object Minimize         extends Action
case object RestoreMinimized extends Action

// Toggle maximize of the focused window (awesome c.maximized / _vertical / _horizontal)
case class ToggleMaximize(mode: core.windows.Maximize) extends Action

// Toggle keep-on-top of the focused window (awesome c.ontop)
case object ToggleOnTop extends Action

// Jump to the oldest urgent window (awesome awful.client.urgent.jumpto)
case object JumpToUrgent extends Action

// Help
case object ShowKeybindings extends Action

// Launcher
case object OpenLauncher extends Action
// Swap the agent view in or out
case object ToggleAgent extends Action

// Screenshot of the focused output (Super+P, grim)
case object Screenshot extends Action

// Lock the screen (Super+L, swaylock)
case object LockScreen extends Action

// Re-read /etc/swc/config.json and re-apply it (awesome awesome.restart)
case object ReloadConfig extends Action

// Show/hide the strut panel (SIGUSR1)
case object TogglePanel extends Action

// Media keys (brightness, volume, playback)
sealed trait MediaAction extends Action
case object BrightnessUp      extends MediaAction
case object BrightnessDown    extends MediaAction
case object KbdBrightnessUp   extends MediaAction
case object KbdBrightnessDown extends MediaAction
case object VolumeUp          extends MediaAction
case object VolumeDown        extends MediaAction
case object VolumeMute        extends MediaAction
case object MicMute           extends MediaAction
// Playback via playerctl
case object MediaPlayPause    extends MediaAction
case object MediaNext         extends MediaAction
case object MediaPrev         extends MediaAction
case object MediaStop         extends MediaAction

// Gamma
sealed trait GammaAction extends Action
case object GammaUp    extends GammaAction
case object GammaDown  extends GammaAction
case object GammaReset extends GammaAction

// Workspace management (Super+1..9, Super+Shift+1..9)
case class SwitchWorkspace(workspace: Int)     extends Action
case class MoveToWorkspace(workspace: Int)     extends Action

// Move the focused window to a workspace and switch there (Super+Ctrl+Shift+1..9)
case class MoveToWorkspaceAndFollow(workspace: Int) extends Action

// Relative workspace switching (Super+Left/Right, awesomewm viewprev/viewnext)
case object PrevWorkspace extends Action
case object NextWorkspace extends Action

// Back to the last viewed workspace (Super+Shift+R, awesome tag history)
case object PreviousWorkspace extends Action

// Virtual terminals: Ctrl+Alt+F1..F12, matched by [[VtSwitch]]
case class SwitchVt(vt: Int) extends Action

/** One line of the `Super+S` overlay: a chord (or chord range) and what it does. */
case class HelpEntry(group: String, chord: String, text: String)

/**
 * A map from keyboard chords to compositor actions.
 *
 * `dispatch` is the pure decision function: given a key event it returns
 * the action to perform. Released events always produce Passthrough so
 * that keybindings are triggered on press only.
 *
 * `helpBindings` lists the help entries in declaration order, each with the
 * chords it documents. [[KeyBindingMap.Builder]] adds a binding and its entry
 * in one call, so the overlay cannot drift from the map.
 */
case class KeyBindingMap(
  bindings:     Map[KeyBinding, Action],
  helpBindings: Vector[(HelpEntry, List[KeyBinding])] = Vector.empty,
):

  def dispatch(event: KeyEvent): Action =
    if event.state == Released then Passthrough
    else
      val cleaned = Modifiers.stripLocks(event.modifiers)
      bindings.getOrElse(KeyBinding(cleaned, event.keysym), Passthrough)

  def +(binding: KeyBinding, action: Action): KeyBindingMap =
    copy(bindings = bindings + (binding -> action))

  /** The overlay entries, in declaration order. */
  def help: Vector[HelpEntry] = helpBindings.map(_._1)

object KeyBindingMap:

  /** Collects bindings together with their help entries. */
  final class Builder:
    private var m       = Map.empty[KeyBinding, Action]
    private var entries = Vector.empty[(HelpEntry, List[KeyBinding])]

    /** Bind every chord to `action`; one entry labelled `A / B / ...`. */
    def bind(group: String, text: String)(chords: KeyBinding*)(action: Action): Unit =
      chords.foreach(k => m += k -> action)
      entries :+= HelpEntry(group, chords.map(KeyNames.label).mkString(" / "), text) -> chords.toList

    /** Bind `chord(i) -> action(i)` for each `i`; one entry labelled `first..last`. */
    def bindRange(group: String, text: String)(range: Range)(chord: Int => KeyBinding)(action: Int => Action): Unit =
      val chords = range.map(chord).toList
      chords.zip(range).foreach((k, i) => m += k -> action(i))
      val label = s"${KeyNames.label(chords.head)}..${KeyNames.keyName(chords.last.keysym)}"
      entries :+= HelpEntry(group, label, text) -> chords

    def result: KeyBindingMap = KeyBindingMap(m, entries)

  // XKB keysym constants
  private inline val XKB_Tab    = 0xff09
  private inline val XKB_Return = 0xff0d
  private inline val XKB_Escape = 0xff1b
  private inline val XKB_Space  = 0x0020
  private inline val XKB_F1     = 0xffbe
  private inline val XKB_F11    = 0xffc8
  private inline val XKB_1      = 0x0031 // '1'

  // XF86 keysym constants (media/laptop keys)
  private inline val XF86_MonBrightnessUp   = 0x1008ff02
  private inline val XF86_MonBrightnessDown = 0x1008ff03
  private inline val XF86_KbdBrightnessUp   = 0x1008ff05
  private inline val XF86_KbdBrightnessDown = 0x1008ff06
  private inline val XF86_AudioRaiseVolume  = 0x1008ff13
  private inline val XF86_AudioLowerVolume  = 0x1008ff11
  private inline val XF86_AudioMute         = 0x1008ff12
  private inline val XF86_AudioMicMute      = 0x1008ffb2
  private inline val XF86_AudioPlay         = 0x1008ff14
  private inline val XF86_AudioPause        = 0x1008ff31
  private inline val XF86_AudioStop         = 0x1008ff15
  private inline val XF86_AudioPrev         = 0x1008ff16
  private inline val XF86_AudioNext         = 0x1008ff17

  // Arrow keys
  private inline val XKB_Left  = 0xff51
  private inline val XKB_Up    = 0xff52
  private inline val XKB_Right = 0xff53
  private inline val XKB_Down  = 0xff54

  private def sup(k: Int): KeyBinding      = KeyBinding(Modifiers.Super, KeySym(k))
  private def supShift(k: Int): KeyBinding = KeyBinding(Modifiers.Super | Modifiers.Shift, KeySym(k))
  private def supCtrl(k: Int): KeyBinding  = KeyBinding(Modifiers.Super | Modifiers.Ctrl, KeySym(k))
  private def supCtrlShift(k: Int): KeyBinding = KeyBinding(Modifiers.Super | Modifiers.Ctrl | Modifiers.Shift, KeySym(k))
  private def bare(k: Int): KeyBinding     = KeyBinding(Modifiers.None, KeySym(k))

  val default: KeyBindingMap =
    val b = Builder()

    // Core compositor bindings
    b.bind("GENERAL", "Open terminal")(sup(XKB_Return))(SpawnTerminal)
    b.bind("GENERAL", "Run launcher")(sup(XKB_Space), sup(0x0072), sup(XKB_Escape))(OpenLauncher) // Super+Space, Super+R, Super+Escape
    b.bind("GENERAL", "Agent view")(sup(0x0061))(ToggleAgent)                         // Super+A
    // awesome: Mod+Shift+C close, Mod+Shift+Q quit; plain Super+Q is unbound
    b.bind("GENERAL", "Close window")(supShift(0x0063))(CloseFocused)                 // Super+Shift+C
    b.bind("GENERAL", "Exit compositor")(supShift(0x0071))(ExitCompositor)            // Super+Shift+Q
    b.bind("GENERAL", "This help")(sup(0x0073))(ShowKeybindings)                      // Super+S
    b.bind("GENERAL", "Screenshot of the focused output")(sup(0x0070))(Screenshot)   // Super+P (grim)
    b.bind("GENERAL", "Lock the screen")(sup(0x006c))(LockScreen)                     // Super+L (swaylock)
    b.bind("GENERAL", "Reload config")(supCtrl(0x0072))(ReloadConfig)                 // Super+Ctrl+R
    b.bind("GENERAL", "Toggle panel")(sup(0x0062))(TogglePanel) // Super+B

    // Focus cycling and window mode toggles
    b.bind("WINDOW MODE", "Focus next window")(sup(0x006a))(FocusNext)               // Super+J
    b.bind("WINDOW MODE", "Focus previous window")(sup(0x006b))(FocusPrev)           // Super+K
    b.bind("WINDOW MODE", "Focus previously focused window")(sup(XKB_Tab))(FocusHistoryBack) // Super+Tab
    b.bind("WINDOW MODE", "Jump to urgent window")(sup(0x0075))(JumpToUrgent)       // Super+U
    b.bind("WINDOW MODE", "Swap with next window")(supShift(0x006a))(SwapNext)       // Super+Shift+J
    b.bind("WINDOW MODE", "Swap with previous window")(supShift(0x006b))(SwapPrev)   // Super+Shift+K
    b.bind("WINDOW MODE", "Move to master")(supCtrl(XKB_Return))(MoveToMaster)      // Super+Ctrl+Return
    b.bind("WINDOW MODE", "Toggle floating")(supCtrl(XKB_Space))(ToggleFloating)    // Super+Ctrl+Space (awesome)
    b.bind("WINDOW MODE", "Minimize")(sup(0x006e))(Minimize)                        // Super+N
    b.bind("WINDOW MODE", "Restore minimized window")(supCtrl(0x006e))(RestoreMinimized) // Super+Ctrl+N
    b.bind("WINDOW MODE", "Toggle maximize")(sup(0x006d))(ToggleMaximize(core.windows.Maximize.Both))                       // Super+M
    b.bind("WINDOW MODE", "Toggle maximize vertically")(supCtrl(0x006d))(ToggleMaximize(core.windows.Maximize.Vertical))    // Super+Ctrl+M
    b.bind("WINDOW MODE", "Toggle maximize horizontally")(supShift(0x006d))(ToggleMaximize(core.windows.Maximize.Horizontal)) // Super+Shift+M
    b.bind("WINDOW MODE", "Toggle keep on top")(sup(0x0074))(ToggleOnTop)          // Super+T
    b.bind("WINDOW MODE", "Toggle fullscreen")(sup(0x0066), sup(XKB_F11))(ToggleFullscreen) // Super+F, Super+F11

    // Master-stack tiling controls (awesome). Super+L is the lock
    // chord, so master width + lives on Super+Ctrl+L only.
    b.bind("TILING", "Master width -")(sup(0x0068), supCtrl(0x0068))(DecreaseMasterRatio) // Super+H, Super+Ctrl+H
    b.bind("TILING", "Master width +")(supCtrl(0x006c))(IncreaseMasterRatio)              // Super+Ctrl+L
    b.bind("TILING", "More master windows")(supShift(0x0068))(IncreaseMasterCount)        // Super+Shift+H
    b.bind("TILING", "Fewer master windows")(supShift(0x006c))(DecreaseMasterCount)       // Super+Shift+L
    // awesome uses Super+Space / Super+Shift+Space; Super+Space stays the launcher
    b.bind("TILING", "Next layout")(supShift(XKB_Space))(NextLayout)                       // Super+Shift+Space
    b.bind("TILING", "Previous layout")(supCtrlShift(XKB_Space))(PrevLayout)               // Super+Ctrl+Shift+Space

    // Workspaces: Super+1..9, Super+Shift+1..9, Super+Left/Right (wraps 9 -> 1)
    b.bindRange("WORKSPACES", "Switch workspace")(1 to 9)(i => sup(XKB_1 + i - 1))(SwitchWorkspace(_))
    b.bindRange("WORKSPACES", "Move window to workspace")(1 to 9)(i => supShift(XKB_1 + i - 1))(MoveToWorkspace(_))
    b.bindRange("WORKSPACES", "Move window to workspace and follow")(1 to 9)(i => supCtrlShift(XKB_1 + i - 1))(MoveToWorkspaceAndFollow(_))
    b.bind("WORKSPACES", "Previous workspace")(sup(XKB_Left))(PrevWorkspace)
    b.bind("WORKSPACES", "Next workspace")(sup(XKB_Right))(NextWorkspace)
    b.bind("WORKSPACES", "Last viewed workspace")(supShift(0x0072))(PreviousWorkspace) // Super+Shift+R

    // Outputs: Super+F1..F5 focus, Super+Shift+F1..F5 move (XKB_KEY_F1 = 0xffbe, F2 = 0xffbf, ...)
    b.bindRange("OUTPUTS", "Focus output")(0 until 5)(i => sup(XKB_F1 + i))(FocusOutput(_))
    b.bindRange("OUTPUTS", "Move window to output")(0 until 5)(i => supShift(XKB_F1 + i))(MoveToOutput(_))
    b.bind("OUTPUTS", "Focus next output")(supCtrl(0x006a))(FocusOutputNext)         // Super+Ctrl+J
    b.bind("OUTPUTS", "Focus previous output")(supCtrl(0x006b))(FocusOutputPrev)     // Super+Ctrl+K
    b.bind("OUTPUTS", "Move window to next output")(sup(0x006f))(MoveToNextOutput) // Super+O

    // Laptop function keys (bare keysyms, no modifier)
    b.bind("MEDIA KEYS", "Display backlight +")(bare(XF86_MonBrightnessUp))(BrightnessUp)
    b.bind("MEDIA KEYS", "Display backlight -")(bare(XF86_MonBrightnessDown))(BrightnessDown)
    b.bind("MEDIA KEYS", "Keyboard backlight +")(bare(XF86_KbdBrightnessUp))(KbdBrightnessUp)
    b.bind("MEDIA KEYS", "Keyboard backlight -")(bare(XF86_KbdBrightnessDown))(KbdBrightnessDown)
    b.bind("MEDIA KEYS", "Volume +5%")(bare(XF86_AudioRaiseVolume))(VolumeUp)
    b.bind("MEDIA KEYS", "Volume -5%")(bare(XF86_AudioLowerVolume))(VolumeDown)
    b.bind("MEDIA KEYS", "Toggle mute")(bare(XF86_AudioMute))(VolumeMute)
    b.bind("MEDIA KEYS", "Toggle mic mute")(bare(XF86_AudioMicMute))(MicMute)
    b.bind("MEDIA KEYS", "Play / pause")(bare(XF86_AudioPlay), bare(XF86_AudioPause))(MediaPlayPause)
    b.bind("MEDIA KEYS", "Next track")(bare(XF86_AudioNext))(MediaNext)
    b.bind("MEDIA KEYS", "Previous track")(bare(XF86_AudioPrev))(MediaPrev)
    b.bind("MEDIA KEYS", "Stop playback")(bare(XF86_AudioStop))(MediaStop)

    // Gamma control: Super+Ctrl+Up/Down to adjust, Super+Ctrl+0 to reset
    b.bind("GAMMA", "Gamma +10%")(supCtrl(XKB_Up))(GammaUp)
    b.bind("GAMMA", "Gamma -10%")(supCtrl(XKB_Down))(GammaDown)
    b.bind("GAMMA", "Reset gamma")(supCtrl(0x0030))(GammaReset)

    b.result
