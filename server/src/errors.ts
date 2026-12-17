/** Only errors constructed here are safe to cross the device boundary. */
export class PublicError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
  }
}

export function invalid(message = "Die Anfrage ist unvollständig."): never {
  throw new PublicError(400, "bad_input", message);
}

export function value(input: unknown, length = 200): string {
  if (typeof input !== "string" || input.length > length || !input.trim()) return invalid();
  return input.trim();
}
