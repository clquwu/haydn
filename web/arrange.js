/**
 * Makes `nodes` the children of `list`, in this order. Nodes that are already in place are not touched, so the
 * keyboard focus stays where it is and screen readers only announce what is new.
 */
export function arrange(list, nodes) {
  const keep = new Set(nodes);
  for (const child of [...list.children]) if (!keep.has(child)) child.remove();
  let next = list.firstElementChild;
  for (const node of nodes) {
    if (node === next) next = next.nextElementSibling;
    else list.insertBefore(node, next);
  }
}
