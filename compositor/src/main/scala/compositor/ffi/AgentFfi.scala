package compositor.ffi

import scala.scalanative.unsafe.*

/** libc calls the agent supervisor needs that posixlib lacks. */
@extern
object AgentFfi:
  /** glibc: `execvp` with an explicit environment (built before `fork`, so the child never allocates). */
  def execvpe(file: CString, argv: Ptr[CString], envp: Ptr[CString]): CInt = extern
