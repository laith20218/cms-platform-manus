type SecureRequest = { v: number; id: string; cap: string; args: Record<string, unknown> };
type SecureResponder = (args: Record<string, unknown>) => string | Error;
type MutableGlobal = Record<string, unknown>;

/** Installs the native WebMessageListener contract for tests. Handlers are
 *  keyed by capability name; no CmsNative methods are exposed or invoked. */
export function installSecureNativeFixture(handlers: Record<string, SecureResponder>): void {
  let onmessage: ((event: { data: string }) => void) | null = null;
  const secure = {
    postMessage(message: string) {
      const request = JSON.parse(message) as SecureRequest;
      const handler = handlers[request.cap];
      let result: string | Error;
      try {
        result = handler ? handler(request.args ?? {}) : new Error(`unhandled capability: ${request.cap}`);
      } catch (error) {
        result = error instanceof Error ? error : new Error('secure responder failed');
      }
      const reply = result instanceof Error
        ? { v: 1, id: request.id, ok: false, code: result.message }
        : { v: 1, id: request.id, ok: true, result };
      setTimeout(() => onmessage?.({ data: JSON.stringify(reply) }), 0);
    },
    get onmessage() { return onmessage; },
    set onmessage(value: ((event: { data: string }) => void) | null) { onmessage = value; },
  };
  (globalThis as unknown as MutableGlobal).cmsNativeSecure = secure;
}

export function removeSecureNativeFixture(): void {
  delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
  delete (globalThis as unknown as MutableGlobal).CmsNative;
}
