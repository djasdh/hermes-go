import 'package:flutter/widgets.dart';

/// Rebuilds only when the value produced by [selector] changes.
///
/// Use this instead of wrapping an entire panel in a [ListenableBuilder] when
/// the controller also notifies for unrelated state such as streaming tokens
/// in the background chat.
class SelectiveListenableBuilder extends StatefulWidget {
  const SelectiveListenableBuilder({
    super.key,
    required this.listenable,
    required this.selector,
    required this.builder,
  });

  final Listenable listenable;
  final Object? Function() selector;
  final WidgetBuilder builder;

  @override
  State<SelectiveListenableBuilder> createState() => _SelectiveListenableBuilderState();
}

class _SelectiveListenableBuilderState extends State<SelectiveListenableBuilder> {
  Object? _selected;

  @override
  void initState() {
    super.initState();
    _selected = widget.selector();
    widget.listenable.addListener(_onChanged);
  }

  @override
  void didUpdateWidget(SelectiveListenableBuilder oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.listenable != widget.listenable) {
      oldWidget.listenable.removeListener(_onChanged);
      widget.listenable.addListener(_onChanged);
    }
    _selected = widget.selector();
  }

  @override
  void dispose() {
    widget.listenable.removeListener(_onChanged);
    super.dispose();
  }

  void _onChanged() {
    final next = widget.selector();
    if (next == _selected) return;
    setState(() => _selected = next);
  }

  @override
  Widget build(BuildContext context) => widget.builder(context);
}
