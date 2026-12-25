import { cancelUpload, observeUploads, startUpload, type Upload } from '@andirayka/resumable-upload';
import { fetch } from 'expo/fetch';
import type { File } from 'expo-file-system';
import { StatusBar } from 'expo-status-bar';
import { useEffect, useState } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';

import { prepareSample, SAMPLE_BYTES } from './sample';

const SERVER = 'http://127.0.0.1:4102';
const mib = (bytes: number) => (bytes / 1024 / 1024).toFixed(0);

type PlainUpload = 'idle' | 'sending' | 'completed' | 'failed';

export default function App() {
  const [file, setFile] = useState<File>();
  const [upload, setUpload] = useState<Upload>();
  const [plain, setPlain] = useState<PlainUpload>('idle');
  const [error, setError] = useState<string>();

  useEffect(() => {
    prepareSample().then(setFile, (reason) => setError(String(reason)));
    return observeUploads((uploads) => setUpload(uploads.at(-1)));
  }, []);

  function start(source: File) {
    setError(undefined);
    startUpload({ fileUri: source.uri, endpoint: `${SERVER}/files` }).catch((reason) => setError(String(reason)));
  }

  async function startPlain(source: File) {
    setPlain('sending');
    try {
      const response = await fetch(`${SERVER}/plain`, { method: 'POST', body: source });
      setPlain(response.ok ? 'completed' : 'failed');
    } catch {
      setPlain('failed');
    }
  }

  const view = error
    ? { color: '#B42318', title: 'Error', big: '!', detail: error }
    : plain !== 'idle'
      ? describePlain(plain)
      : describe(upload, file !== undefined);
  const active = upload && ['queued', 'uploading', 'waiting'].includes(upload.status);

  return (
    <View style={styles.screen}>
      <StatusBar style="light" />
      <View style={[styles.panel, { backgroundColor: view.color }]}>
        <Text style={styles.title} testID="status">
          {view.title}
        </Text>
        <Text style={styles.big} adjustsFontSizeToFit numberOfLines={1}>
          {view.big}
        </Text>
        {upload && upload.status !== 'canceled' && plain === 'idle' && (
          <View style={styles.track}>
            <View style={[styles.fill, { width: `${(upload.bytesConfirmed / upload.bytesTotal) * 100}%` }]} />
          </View>
        )}
        <Text style={styles.detail}>{view.detail}</Text>
      </View>

      <View style={styles.actions}>
        {file && plain === 'idle' && (
          <>
            <Button id="start" label={active ? 'Start same file again' : 'Upload'} onPress={() => start(file)} />
            {active ? (
              <Button id="cancel" label="Cancel" quiet onPress={() => cancelUpload(upload.id)} />
            ) : (
              <Button id="plain" label="Plain fetch" quiet onPress={() => startPlain(file)} />
            )}
          </>
        )}
      </View>
    </View>
  );
}

function describePlain(state: Exclude<PlainUpload, 'idle'>) {
  return {
    sending: { color: '#5B4B00', title: 'Plain fetch', big: 'Sending', detail: 'Lives only as long as this app process.' },
    completed: { color: '#0B6B3A', title: 'Plain fetch', big: 'Done', detail: `${mib(SAMPLE_BYTES)} MiB sent in one request` },
    failed: { color: '#B42318', title: 'Plain fetch', big: 'Failed', detail: 'It must start again from zero.' },
  }[state];
}

function describe(upload: Upload | undefined, ready: boolean) {
  if (!upload) {
    return ready
      ? { color: '#1F2937', title: 'No upload', big: `${mib(SAMPLE_BYTES)} MiB`, detail: 'Random test file, ready to send' }
      : { color: '#1F2937', title: 'Preparing', big: '…', detail: 'Creating the test file' };
  }
  const big = `${Math.floor((upload.bytesConfirmed / upload.bytesTotal) * 100)}%`;
  const detail = `${mib(upload.bytesConfirmed)} of ${mib(upload.bytesTotal)} MiB confirmed by the server`;
  switch (upload.status) {
    case 'queued':
      return { color: '#1F2937', title: 'Queued', big, detail };
    case 'uploading':
      return { color: '#1D4ED8', title: 'Uploading', big, detail };
    case 'waiting':
      return { color: '#8A3B00', title: 'Waiting to retry', big, detail: `${detail}\n${upload.message}` };
    case 'completed':
      return { color: '#0B6B3A', title: 'Completed', big, detail };
    case 'failed':
      return { color: '#B42318', title: 'Failed', big, detail: upload.message };
    case 'canceled':
      return { color: '#4B5563', title: 'Canceled', big: 'Stopped', detail: 'Cancel also deletes the partial file on the server' };
  }
}

function Button({ id, label, quiet, onPress }: { id: string; label: string; quiet?: boolean; onPress: () => void }) {
  return (
    <Pressable
      testID={id}
      accessibilityRole="button"
      onPress={onPress}
      style={({ pressed }) => [styles.button, quiet && styles.quiet, pressed && styles.pressed]}
    >
      <Text style={[styles.buttonText, quiet && styles.quietText]}>{label}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: '#0B0F17' },
  panel: { flex: 1, justifyContent: 'center', paddingHorizontal: 28, borderBottomLeftRadius: 32, borderBottomRightRadius: 32 },
  title: { color: '#fff', fontSize: 30, fontWeight: '700' },
  big: { color: '#fff', fontSize: 104, fontWeight: '800', fontVariant: ['tabular-nums'] },
  track: { height: 16, borderRadius: 8, backgroundColor: 'rgba(255,255,255,0.28)', overflow: 'hidden', marginVertical: 16 },
  fill: { height: '100%', backgroundColor: '#fff' },
  detail: { color: '#fff', fontSize: 20, lineHeight: 28 },
  actions: { padding: 20, paddingBottom: 48, gap: 12, minHeight: 216, justifyContent: 'center' },
  button: { height: 68, borderRadius: 20, backgroundColor: '#fff', alignItems: 'center', justifyContent: 'center' },
  quiet: { backgroundColor: 'transparent', borderWidth: 2, borderColor: '#6B7280' },
  pressed: { opacity: 0.6 },
  buttonText: { color: '#0B0F17', fontSize: 22, fontWeight: '700' },
  quietText: { color: '#fff' },
});
