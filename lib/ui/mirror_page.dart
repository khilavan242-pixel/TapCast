import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../state/cast_controller.dart';
import 'devices_sheet.dart';

/// Shows the phone screen on the TV: the phone serves a live stream and the TV plays it over DLNA.
class MirrorPage extends StatefulWidget {
  const MirrorPage({super.key, required this.controller});

  final CastController controller;

  @override
  State<MirrorPage> createState() => _MirrorPageState();
}

class _MirrorPageState extends State<MirrorPage> {
  String _format = 'ts';
  String _quality = 'balanced';
  String _fill = 'fit';
  bool _keepScreen = true;
  String _status = 'idle';
  String _message = '';
  String _tv = '';
  int _clients = 0;
  int _kb = 0;
  final List<String> _log = [];
  StreamSubscription<Map<dynamic, dynamic>>? _sub;

  CastController get c => widget.controller;

  bool get _on => _status == 'starting' || _status == 'streaming' || _status == 'lost';

  @override
  void initState() {
    super.initState();
    _sub = c.native.events.listen(_onEvent);
    c.native.mirrorState().then((m) {
      if (m != null && mounted) _apply(m);
    }).catchError((Object _) {});
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  void _onEvent(Map<dynamic, dynamic> e) {
    if (e['type'] != 'mirror' || !mounted) return;
    setState(() {
      final line = e['log'] as String?;
      if (line != null) {
        _log.add(line);
        if (_log.length > 10) _log.removeAt(0);
      } else {
        _apply(e);
      }
    });
  }

  void _apply(Map<dynamic, dynamic> e) {
    _status = (e['status'] as String?) ?? _status;
    _message = (e['message'] as String?) ?? '';
    _tv = (e['tv'] as String?) ?? _tv;
    _clients = (e['clients'] as num?)?.toInt() ?? _clients;
    _kb = (e['kb'] as num?)?.toInt() ?? _kb;
    if (!_on) {
      _clients = 0;
      _tv = '';
    }
  }

  Future<void> _start() async {
    if (!await ensureDevice(context, c)) return;
    final d = c.device;
    if (d == null) return;
    setState(() {
      _log.clear();
      _status = 'starting';
      _message = 'Starting…';
    });
    try {
      await c.native.mirrorStart(d, format: _format, quality: _quality, fill: _fill, keepScreen: _keepScreen);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _status = 'error';
        _message = e.message ?? 'Could not start';
      });
    }
  }

  Future<void> _stop() async {
    await c.native.mirrorStop();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    return ListenableBuilder(
      listenable: c,
      builder: (context, _) {
        return ListView(
          padding: const EdgeInsets.all(16),
          children: [
            Card(
              child: ListTile(
                leading: const Icon(Icons.tv_rounded),
                title: Text(c.device?.name ?? 'No TV chosen'),
                subtitle: const Text('The screen shows on this TV'),
                trailing: TextButton(
                  onPressed: _on ? null : () => showDevicesSheet(context, c),
                  child: const Text('Change'),
                ),
              ),
            ),
            const SizedBox(height: 16),
            Text('Stream type', style: theme.textTheme.titleSmall),
            const SizedBox(height: 6),
            SegmentedButton<String>(
              segments: const [
                ButtonSegment(value: 'ts', label: Text('Live TS')),
                ButtonSegment(value: 'hls', label: Text('HLS')),
              ],
              selected: {_format},
              onSelectionChanged: _on ? null : (v) => setState(() => _format = v.first),
            ),
            const SizedBox(height: 4),
            Text('If the TV shows nothing, stop and try the other type.', style: theme.textTheme.bodySmall),
            const SizedBox(height: 16),
            Text('Quality', style: theme.textTheme.titleSmall),
            const SizedBox(height: 6),
            SegmentedButton<String>(
              segments: const [
                ButtonSegment(value: 'low', label: Text('Low delay')),
                ButtonSegment(value: 'balanced', label: Text('Balanced')),
                ButtonSegment(value: 'high', label: Text('High')),
              ],
              selected: {_quality},
              onSelectionChanged: _on ? null : (v) => setState(() => _quality = v.first),
            ),
            const SizedBox(height: 16),
            Text('Picture on the TV', style: theme.textTheme.titleSmall),
            const SizedBox(height: 6),
            SegmentedButton<String>(
              segments: const [
                ButtonSegment(value: 'fit', label: Text('Fit')),
                ButtonSegment(value: 'stretch', label: Text('Stretch to fill')),
              ],
              selected: {_fill},
              onSelectionChanged: _on ? null : (v) => setState(() => _fill = v.first),
            ),
            const SizedBox(height: 4),
            Text(
              'Fit keeps the shape (side bars when the phone is upright). Turn the phone sideways to fill the TV. '
              'Stretch fills the TV but looks wide; keep the phone in the way you start it.',
              style: theme.textTheme.bodySmall,
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Keep phone display on'),
              subtitle: const Text('The screen stays on (dimmed) while mirroring. Works while mirroring too.'),
              value: _keepScreen,
              onChanged: (v) {
                setState(() => _keepScreen = v);
                if (_on) c.native.mirrorKeepScreen(v).catchError((Object _) {});
              },
            ),
            const SizedBox(height: 12),
            if (_on)
              FilledButton.icon(
                onPressed: _stop,
                style: FilledButton.styleFrom(backgroundColor: scheme.error, foregroundColor: scheme.onError),
                icon: const Icon(Icons.stop_rounded),
                label: const Text('Stop mirroring'),
              )
            else
              FilledButton.icon(
                onPressed: _start,
                icon: const Icon(Icons.screen_share_rounded),
                label: const Text('Start mirroring'),
              ),
            const SizedBox(height: 12),
            if (_message.isNotEmpty)
              Text(_message, style: theme.textTheme.bodyLarge?.copyWith(color: (_status == 'error' || _status == 'lost') ? scheme.error : null)),
            if (_on)
              Padding(
                padding: const EdgeInsets.only(top: 4),
                child: Text(
                  'TV: ${_tv.isEmpty ? '…' : _tv}   Connections: $_clients   Sent: ${(_kb / 1024).toStringAsFixed(1)} MB',
                  style: theme.textTheme.bodySmall,
                ),
              ),
            if (_log.isNotEmpty) ...[
              const SizedBox(height: 12),
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(color: scheme.surfaceContainerHighest, borderRadius: BorderRadius.circular(12)),
                child: Text(_log.join('\n'), style: theme.textTheme.bodySmall),
              ),
            ],
            const SizedBox(height: 20),
            Text(
              'The picture reaches the TV after a few seconds. Apps that block screen recording '
              '(some video and banking apps) show black.',
              style: theme.textTheme.bodySmall,
            ),
          ],
        );
      },
    );
  }
}
