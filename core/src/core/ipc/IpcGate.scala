package core.ipc

import swc.ipc.*

object IpcGate:
  /** One request line on a connection granted `granted`: a reply to send now, or a command to dispatch. */
  def admit(granted: Capability, line: String): Either[IpcResponse, IpcCommand] =
    IpcCodec.parse(line) match
      case Left(msg)  => Left(Err(msg))
      case Right(cmd) => Capability.authorize(granted, cmd)
