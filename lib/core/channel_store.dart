import 'account_store.dart';
import 'crypto_contract.dart';

/// Encrypted persistence over the native platform channel.
///
/// Pure Dart on purpose: the channel itself is injected as a
/// [ChannelInvoker], so this file has no Flutter dependency and can be
/// unit-tested / analyzed with plain `dart`. The Flutter layer wires it up
/// with the real MethodChannel, exactly:
///
/// ```dart
/// import 'package:flutter/services.dart';
/// const channel = MethodChannel(CryptoContract.channelName); // cf-multi/native
/// final kv = ChannelKvStore(
///   invoke: (method, args) => channel.invokeMethod<Object?>(method, args),
/// );
/// ```
///
/// Fail-closed contract: values are encrypted by native code BEFORE any
/// file write, and decrypted only after a file read. If encrypt/decrypt is
/// unavailable, returns null/empty, or echoes the plaintext back, this
/// throws [CryptoUnavailableException] and writes NOTHING. There is no
/// plaintext fallback path in this file.
typedef ChannelInvoker = Future<Object?> Function(
  String method,
  Map<String, Object?> arguments,
);

class ChannelKvStore implements KvStore {
  ChannelKvStore({required ChannelInvoker invoke, this.directory = 'cf-multi'})
    : _invoke = invoke;

  final ChannelInvoker _invoke;

  /// Logical directory handed to native code; native resolves it inside the
  /// app sandbox. Keys are sanitized before joining (see [_pathFor]).
  final String directory;

  String _pathFor(String key) {
    if (key.isEmpty ||
        key.contains('..') ||
        !RegExp(r'^[A-Za-z0-9._-]+$').hasMatch(key)) {
      throw ArgumentError.value(key, 'key', 'unsafe storage key');
    }
    return '$directory/$key.enc';
  }

  Future<Object?> _call(String method, Map<String, Object?> args) async {
    try {
      return await _invoke(method, args);
    } on CryptoUnavailableException {
      rethrow;
    } catch (_) {
      // Deliberately do not embed the native error or arguments: either
      // could contain plaintext or secret material.
      throw CryptoUnavailableException(
        'native channel call "$method" failed on ${CryptoContract.channelName}',
      );
    }
  }

  /// True only if native crypto positively reports usable. Any failure or
  /// non-true answer means unavailable (fail closed).
  Future<bool> isCryptoAvailable() async {
    try {
      return await _invoke(CryptoContract.methodCryptoAvailable, const {}) ==
          true;
    } catch (_) {
      return false;
    }
  }

  @override
  Future<void> write(String key, String value) async {
    final path = _pathFor(key);
    final ciphertext = await _call(CryptoContract.methodEncrypt, {
      'plaintext': value,
    });
    if (ciphertext is! String || ciphertext.isEmpty) {
      throw CryptoUnavailableException(
        'native encrypt returned no ciphertext; refusing plaintext fallback',
      );
    }
    if (ciphertext == value) {
      throw CryptoUnavailableException(
        'native encrypt echoed plaintext; refusing to store it',
      );
    }
    final ok = await _call(CryptoContract.methodWriteFile, {
      'path': path,
      'contents': ciphertext,
    });
    if (ok != true) {
      throw CryptoOperationException('native file write did not confirm');
    }
  }

  @override
  Future<String?> read(String key) async {
    final path = _pathFor(key);
    final contents = await _call(CryptoContract.methodReadFile, {'path': path});
    if (contents == null) return null; // genuinely absent
    if (contents is! String || contents.isEmpty) {
      throw CryptoOperationException('stored ciphertext is malformed');
    }
    final plaintext = await _call(CryptoContract.methodDecrypt, {
      'ciphertext': contents,
    });
    if (plaintext is! String) {
      throw CryptoUnavailableException(
        'native decrypt returned no plaintext; refusing plaintext fallback',
      );
    }
    return plaintext;
  }

  @override
  Future<void> delete(String key) async {
    final ok = await _call(CryptoContract.methodDeleteFile, {
      'path': _pathFor(key),
    });
    if (ok != true) {
      throw CryptoOperationException('native file delete did not confirm');
    }
  }
}
