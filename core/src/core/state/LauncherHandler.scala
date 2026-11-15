package core.state

import kyo.*
import core.input.LauncherInput
import core.widget.TextField
import core.launcher.PathSearch

/**
 * Pure launcher input handling.
 *
 * Manages the launcher text buffer and emits ShellEffects for
 * the compositor shell to show/hide/update the launcher widget.
 */
object LauncherHandler:

  def openLauncher(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- if s.launcherText.isDefined then closeLauncher  // toggle off
           else
             for
               _ <- Var.set(s.copy(
                      launcherText          = Some(""),
                      launcherCandidates    = Vector.empty,
                      launcherMatch         = None,
                      launcherScanning      = true,
                      launcherSubmitPending = false
                    ))
               _ <- Emit.value(ShellEffect.ShowLauncher)
             yield ()
    yield ()

  def closeLauncher(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      _ <- Var.set(s.copy(
             launcherText          = None,
             launcherCandidates    = Vector.empty,
             launcherMatch         = None,
             launcherScanning      = false,
             launcherSubmitPending = false
           ))
      _ <- Emit.value(ShellEffect.HideLauncher)
    yield ()

  /** The spawn half of a submit: the best match, or `sh -c` of the typed text. */
  private def spawnEffectFor(s: CompositorState)(using Frame): Unit < Emit[ShellEffect] =
    s.launcherMatch match
      case Some(matched) => Emit.value(ShellEffect.SpawnProcess(List(matched)))
      case None =>
        s.launcherText.filter(_.nonEmpty) match
          case Some(text) => Emit.value(ShellEffect.SpawnProcess(List("sh", "-c", text)))
          case None       => ((): Unit < Emit[ShellEffect])

  /** Close the launcher and spawn against `s`'s current match/text. */
  private def finishSubmit(s: CompositorState)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      _ <- Var.set(s.copy(
             launcherText          = None,
             launcherCandidates    = Vector.empty,
             launcherMatch         = None,
             launcherScanning      = false,
             launcherSubmitPending = false
           ))
      _ <- Emit.value(ShellEffect.HideLauncher)
      _ <- spawnEffectFor(s)
    yield ()

  /**
   * The shell's `$PATH` scan (`InputEvent.LauncherCandidates`) lands
   * once per directory; `complete` marks the delivery that ends the walk.
   * Stores the candidate list and re-ranks against whatever text is typed so
   * far. A submit that arrived mid-scan (`launcherSubmitPending`)
   * runs at the complete delivery, against the final ranking.
   */
  def setCandidates(names: Vector[String], complete: Boolean)(using Frame): Unit < (Var[CompositorState] & Emit[ShellEffect]) =
    for
      s <- Var.get[CompositorState]
      text = s.launcherText.getOrElse("")
      s1 = s.copy(
             launcherCandidates = names,
             launcherMatch      = PathSearch.rank(names, text).headOption,
             launcherScanning   = !complete
           )
      _ <- if complete && s1.launcherSubmitPending then finishSubmit(s1)
           else Var.set(s1)
    yield ()

  def handleInput(input: LauncherInput)(using Frame): Boolean < (Var[CompositorState] & Emit[ShellEffect]) =
    def updateText(s: CompositorState, newText: String): Boolean < (Var[CompositorState] & Emit[ShellEffect]) =
      val newMatch = PathSearch.rank(s.launcherCandidates, newText).headOption
      for
        _ <- Var.set(s.copy(launcherText = Some(newText), launcherMatch = newMatch))
        _ <- Emit.value(ShellEffect.UpdateLauncherText(newText))
      yield true

    for
      s <- Var.get[CompositorState]
      result <- s.launcherText match
        case None => false: Boolean < (Var[CompositorState] & Emit[ShellEffect])
        case Some(text) =>
          // A submit while the scan is still running is pending —
          // the text is already committed, so every other key is a no-op
          // except Cancel, which closes without spawning.
          if s.launcherSubmitPending then
            input match
              case LauncherInput.Cancel => closeLauncher.andThen(true)
              case _                    => true: Boolean < (Var[CompositorState] & Emit[ShellEffect])
          else
            input match
              case LauncherInput.Character(_) | LauncherInput.Backspace =>
                updateText(s, TextField.atEnd(text).handle(input).buffer)
              case LauncherInput.Submit =>
                if s.launcherScanning then
                  Var.set(s.copy(launcherSubmitPending = true)).andThen(true)
                else
                  finishSubmit(s).andThen(true)
              case LauncherInput.Cancel =>
                closeLauncher.andThen(true)
              // The launcher edits at the end of its text (the cursor is drawn
              // there), so cursor movement is consumed and changes nothing.
              case LauncherInput.Up | LauncherInput.Down | LauncherInput.Left |
                   LauncherInput.Right | LauncherInput.Home | LauncherInput.End | LauncherInput.Delete =>
                true: Boolean < (Var[CompositorState] & Emit[ShellEffect])
    yield result
