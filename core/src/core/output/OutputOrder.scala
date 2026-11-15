package core.output

/**
 * Stable output orders. `CompositorState.outputOrder` is hotplug order and
 * changes when a screen re-plugs; [[spatial]] depends only on the layout
 * (awesome `awful.screen.focus_relative`).
 */
object OutputOrder:

  /** Left to right, then top to bottom; the output name breaks ties. */
  def spatial(outputs: Iterable[OutputInfo]): List[OutputId] =
    outputs.toList
      .sortBy(o => (o.layoutX, o.layoutY, OutputId.value(o.id)))
      .map(_.id)
