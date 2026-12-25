import type { StartOptions, Upload } from './types';

export type NativeUploads = {
  start(options: StartOptions): Promise<Upload>;
  cancel(id: string): Promise<void>;
  list(): Promise<Upload[]>;
  addListener(event: 'onChange', listener: (event: { uploads: Upload[] }) => void): { remove(): void };
};

/** Takes the platform and the native module as arguments so that it can be tested without a device. */
export function createClient(platform: string, loadNative: () => NativeUploads) {
  let loaded: NativeUploads | undefined;
  function native() {
    if (platform !== 'android') {
      throw new Error(`@andirayka/resumable-upload supports Android only. It has no implementation for "${platform}".`);
    }
    return (loaded ??= loadNative());
  }

  return {
    /**
     * Starts an upload and resolves once it is saved on the device. Calling it again with the same
     * unchanged file and endpoint returns the upload that already exists.
     */
    async startUpload(options: StartOptions): Promise<Upload> {
      return native().start(options);
    },

    /** Stops an upload and deletes the partial file on the server. Does nothing if it already finished. */
    async cancelUpload(id: string): Promise<void> {
      await native().cancel(id);
    },

    /** All unfinished uploads, plus those that finished in the last seven days. */
    async listUploads(): Promise<Upload[]> {
      return native().list();
    },

    /** Calls `listener` with the current list, and again after every change. Returns an unsubscribe function. */
    observeUploads(listener: (uploads: Upload[]) => void): () => void {
      const module = native();
      let newerEventSeen = false;
      let active = true;
      const subscription = module.addListener('onChange', ({ uploads }) => {
        newerEventSeen = true;
        listener(uploads);
      });
      void module.list().then((uploads) => {
        if (active && !newerEventSeen) listener(uploads);
      });
      return () => {
        active = false;
        subscription.remove();
      };
    },
  };
}
