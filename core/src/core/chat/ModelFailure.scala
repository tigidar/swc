package core.chat

import core.text.Sanitize

/**
 * The transcript line for a query's `error` that carries a `code`
 * (`Serve.WireCodes`): the cause in plain
 * words and the next step, so the operator acts on it without a journal. The
 * four known codes have fixed texts; any other code shows itself and the
 * harness's `message`, untrusted (agentica-window design §5): sanitised and cut
 * to one line of at most [[MaxChars]] characters.
 */
object ModelFailure:

  val NoClaude          = "no-claude"
  val LoginNeeded       = "login-needed"
  val NoCredential      = "no-credential"
  val ModeldUnavailable = "modeld-unavailable"

  val NoClaudeLine          = "The model program `claude` is not on the agent's PATH (modules.swc.agent.path)."
  val LoginNeededLine       = "`claude` is not logged in. Run `claude` in a terminal and log in, then ask again."
  val NoCredentialLine      = "No API key for this provider. Run `agentica-cred add <provider>`."
  val ModeldUnavailableLine = "The model service is not running: `systemctl --user status agentica-modeld`."

  /** An unknown code's line keeps at most this many characters. */
  val MaxChars = 200

  def line(code: String, message: String): String = code match
    case NoClaude          => NoClaudeLine
    case LoginNeeded       => LoginNeededLine
    case NoCredential      => NoCredentialLine
    case ModeldUnavailable => ModeldUnavailableLine
    case other             => oneLine(s"${other.take(MaxChars)}: ${message.take(MaxChars * 4)}")

  /** Sanitised, its line breaks made spaces, trimmed, at most [[MaxChars]] characters. */
  private def oneLine(text: String): String =
    Sanitize.text(text).replace('\n', ' ').trim.take(MaxChars)
