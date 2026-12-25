import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import { createClient, type NativeUploads } from './client';

export type { StartOptions, Upload, UploadState } from './types';

export const { startUpload, cancelUpload, listUploads, observeUploads } = createClient(Platform.OS, () =>
  requireNativeModule<NativeUploads>('ResumableUpload'),
);
