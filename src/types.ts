export type StartOptions = {
  /** A `file://` URI of a file that stays in place until the upload finishes. */
  fileUri: string;
  /** The tus creation URL, for example `https://example.com/files`. */
  endpoint: string;
  /** Sent with every request to the endpoint's origin. Saved on the device until the upload is forgotten. */
  headers?: Record<string, string>;
};

export type UploadState =
  /** Accepted. Android has not run it yet. */
  | { status: 'queued' }
  | { status: 'uploading' }
  /** The last attempt failed, for example because of an outage. It retries by itself. */
  | { status: 'waiting'; message: string }
  | { status: 'completed'; uploadUrl: string }
  /** Retrying by itself would not help. */
  | { status: 'failed'; code: 'source_missing' | 'source_changed' | 'rejected'; message: string }
  | { status: 'canceled' };

export type Upload = {
  /** The same unchanged file and endpoint always give the same id. */
  id: string;
  fileUri: string;
  endpoint: string;
  bytesTotal: number;
  /** Bytes the server has confirmed, not bytes handed to the network. */
  bytesConfirmed: number;
} & UploadState;
