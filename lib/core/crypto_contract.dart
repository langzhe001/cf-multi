/// Shared crypto / envelope contract between Dart and the Kotlin side.
///
/// The Kotlin implementation MUST use exactly these channel, method, field
/// and algorithm names. Changing any constant here is a breaking format
/// change and requires bumping [CryptoContract.envelopeVersion].
///
/// Security rule for the whole app: there is NO plaintext fallback anywhere.
/// If native crypto is unavailable, callers fail closed with
/// [CryptoUnavailableException] instead of storing secrets in the clear.
abstract final class CryptoContract {
  /// Platform channel name. Flutter side:
  /// `const MethodChannel(CryptoContract.channelName)`.
  static const String channelName = 'cf-multi/native';

  // --- Method names on [channelName] -------------------------------------
  /// args: `{plaintext: String}` -> `String` ciphertext envelope (base64).
  static const String methodEncrypt = 'encrypt';

  /// args: `{ciphertext: String}` -> `String` plaintext.
  static const String methodDecrypt = 'decrypt';

  /// args: `{path: String}` -> `String?` file contents, null if absent.
  static const String methodReadFile = 'readFile';

  /// args: `{path: String, contents: String}` -> `bool` true on success.
  /// Contents passed here must already be ciphertext (see ChannelKvStore).
  static const String methodWriteFile = 'writeFile';

  /// args: `{path: String}` -> `bool`.
  static const String methodDeleteFile = 'deleteFile';

  /// args: `{}` -> `bool` whether native crypto (Keystore) is usable.
  static const String methodCryptoAvailable = 'cryptoAvailable';

  // --- Envelope format ----------------------------------------------------
  static const int envelopeVersion = 1;
  static const String credentialsFormat = 'cf-multi.credentials';
  static const String metadataFormat = 'cf-multi.metadata';

  /// Placeholder KDF identifier for the native side. The passphrase KDF runs
  /// natively (or in a vetted library); Dart only carries the parameters in
  /// the envelope so an export stays self-describing. Kotlin must either
  /// implement this exact KDF or bump the envelope version with a new id.
  static const String kdfAlgorithm = 'PBKDF2-HMAC-SHA256';
  static const int defaultKdfIterations = 310000;
  static const int minKdfIterations = 100000;

  static const String cipherAlgorithm = 'AES-256-GCM';
  static const int saltBytes = 16;
  static const int nonceBytes = 12;
  static const int keyBytes = 32;

  // JSON field names (shared with Kotlin).
  static const String fieldFormat = 'format';
  static const String fieldVersion = 'version';
  static const String fieldKdf = 'kdf';
  static const String fieldKdfAlgorithm = 'algorithm';
  static const String fieldKdfIterations = 'iterations';
  static const String fieldKdfSalt = 'salt';
  static const String fieldCipher = 'cipher';
  static const String fieldCipherAlgorithm = 'algorithm';
  static const String fieldCipherNonce = 'nonce';
  static const String fieldCiphertext = 'ciphertext';
}

/// Native crypto is missing/unusable. Callers must fail closed: never fall
/// back to plaintext storage when this is thrown.
class CryptoUnavailableException implements Exception {
  CryptoUnavailableException(this.message);
  final String message;
  @override
  String toString() => 'CryptoUnavailableException: $message';
}

/// A crypto operation ran but failed (bad ciphertext, tampering, IO error).
/// Messages must never contain plaintext, keys, or cookie/token values.
class CryptoOperationException implements Exception {
  CryptoOperationException(this.message);
  final String message;
  @override
  String toString() => 'CryptoOperationException: $message';
}
