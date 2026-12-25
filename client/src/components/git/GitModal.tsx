import {
  Alert,
  AlertDescription,
  AlertIcon,
  Box,
  Button,
  Code,
  FormControl,
  FormHelperText,
  FormLabel,
  Input,
  Modal,
  ModalBody,
  ModalCloseButton,
  ModalContent,
  ModalFooter,
  ModalHeader,
  ModalOverlay,
  Spinner,
  Text,
  useToast,
} from '@chakra-ui/react';
import { Dispatch, FormEvent, FunctionComponent, useEffect, useState } from 'react';

import api from '../../api';
import GitSource from '../../model/GitSource';
import { CollectionsAction, CollectionsActionType } from '../../state/collections';
import { BASE_PATH, errorToast, successToast } from '../../utils';
import GroupsInput from '../groupsInput';

type GitModalProps = {
  isOpen: boolean;
  onClose: () => void;
  dispatchCollections: Dispatch<CollectionsAction>;
  // an existing connection
  sourceId?: number;
  // or: connect this existing collection. With neither, a new collection is created.
  collectionId?: number;
  collectionName?: string;
  defaultGroups?: string[];
};

type GitForm = {
  url: string;
  branch: string;
  path: string;
  username: string;
  token: string;
  groups: string[];
};

async function readOrThrow(res: Response): Promise<any> {
  if (res.status === 200) return res.json();
  let message = `The server answered ${res.status}`;
  try {
    message = (await res.json()).message ?? message;
  } catch (e) {
    // not JSON
  }
  throw new Error(message);
}

const GitModal: FunctionComponent<GitModalProps> = ({
  isOpen,
  onClose,
  dispatchCollections,
  sourceId,
  collectionId,
  collectionName,
  defaultGroups,
}) => {
  const toast = useToast();
  const [source, setSource] = useState<GitSource>();
  const [form, setForm] = useState<GitForm>({
    url: '',
    branch: 'main',
    path: '',
    username: '',
    token: '',
    groups: defaultGroups ?? [],
  });
  const [isBusy, setIsBusy] = useState(false);
  const [error, setError] = useState('');
  const [webhookSecret, setWebhookSecret] = useState('');
  const [isDisconnecting, setIsDisconnecting] = useState(false);

  function showSource(s: GitSource) {
    setSource(s);
    setForm({
      url: s.url,
      branch: s.branch,
      path: s.path,
      username: s.username,
      token: '',
      groups: s.groups ?? [],
    });
    if (s.webhookSecret) setWebhookSecret(s.webhookSecret);
  }

  useEffect(() => {
    if (!sourceId) return;
    api
      .getGitSource(sourceId)
      .then(readOrThrow)
      .then(showSource)
      .catch((e) => setError(e.message));
  }, [sourceId]);

  async function refreshCollections() {
    const collections = await readOrThrow(await api.getCollections());
    dispatchCollections({ type: CollectionsActionType.REFRESH, collections });
  }

  async function act(action: () => Promise<void>) {
    if (isBusy) return;
    setIsBusy(true);
    setError('');
    try {
      await action();
    } catch (e: any) {
      setError(e.message);
      // the server also stores why a sync failed
      if (source) {
        const res = await api.getGitSource(source.id);
        if (res.ok) setSource(await res.json());
      }
    } finally {
      setIsBusy(false);
    }
  }

  const save = () =>
    act(async () => {
      const { token, ...rest } = form;
      if (source) {
        const body = token ? form : rest;
        showSource(await readOrThrow(await api.updateGitSource(source.id, body)));
        successToast('Saved and synced.', toast);
      } else {
        const created = await api.createGitSource({ ...form, collectionId });
        showSource(await readOrThrow(created));
        successToast('The collection is connected to git.', toast);
      }
      await refreshCollections();
    });

  const sync = () =>
    act(async () => {
      if (!source) return;
      showSource(await readOrThrow(await api.syncGitSource(source.id)));
      await refreshCollections();
      successToast('Synced.', toast);
    });

  const resetSecret = () =>
    act(async () => {
      if (!source) return;
      showSource(await readOrThrow(await api.resetGitWebhookSecret(source.id)));
    });

  const disconnect = () =>
    act(async () => {
      if (!source) return;
      const res = await api.deleteGitSource(source.id);
      if (res.status !== 200) return readOrThrow(res);
      await refreshCollections();
      successToast('Disconnected. The collection can be edited here now.', toast);
      onClose();
    });

  function handleSubmit(e: FormEvent) {
    e.preventDefault();
    save();
  }

  async function copy(text: string) {
    try {
      // NOTE: navigator.clipboard only exists on https and localhost
      if (navigator.clipboard) {
        await navigator.clipboard.writeText(text);
      } else {
        const area = document.createElement('textarea');
        area.value = text;
        // inside the modal, which otherwise takes the focus back
        (document.querySelector('[role="dialog"]') ?? document.body).appendChild(area);
        area.select();
        document.execCommand('copy');
        area.remove();
      }
      successToast('Copied to clipboard.', toast);
    } catch (e) {
      errorToast('Could not copy.', toast);
    }
  }

  const field = (
    key: 'url' | 'branch' | 'path' | 'username' | 'token',
    label: string,
    placeholder: string,
    help?: string,
  ) => (
    <FormControl mb="3" isRequired={key === 'url' || key === 'branch'}>
      <FormLabel fontSize="sm" mb="1" htmlFor={`git-${key}`}>
        {label}
      </FormLabel>
      <Input
        id={`git-${key}`}
        size="sm"
        placeholder={placeholder}
        value={form[key]}
        type={key === 'token' ? 'password' : 'text'}
        autoComplete={key === 'token' ? 'new-password' : 'off'}
        onChange={(e) => setForm({ ...form, [key]: e.target.value })}
      />
      {help && (
        <FormHelperText fontSize="xs" mt="1">
          {help}
        </FormHelperText>
      )}
    </FormControl>
  );

  const webhookUrl = source
    ? `${window.location.origin}${BASE_PATH.replace(/\/$/, '')}${source.webhookPath}`
    : '';

  const heading = source
    ? 'Git connection'
    : collectionId
    ? `Connect "${collectionName}" to git`
    : 'New collection from git';

  return (
    <Modal isOpen={isOpen} onClose={onClose} size="xl" scrollBehavior="inside">
      <ModalOverlay />
      <ModalContent>
        <ModalHeader>{heading}</ModalHeader>
        <ModalCloseButton />
        <ModalBody>
          {source && (
            <Box fontSize="sm" mb="4">
              Last sync:{' '}
              {source.lastSyncAt ? new Date(source.lastSyncAt).toLocaleString() : 'never'}
              {source.lastCommit && (
                <>
                  , commit <Code>{source.lastCommit.slice(0, 8)}</Code>
                </>
              )}
            </Box>
          )}
          {(error || source?.lastError) && (
            <Alert status="error" mb="4" fontSize="sm">
              <AlertIcon />
              <AlertDescription style={{ overflowWrap: 'anywhere' }}>
                {error || `Last sync failed: ${source?.lastError}`}
              </AlertDescription>
            </Alert>
          )}
          {source && source.missingSecrets.length > 0 && (
            <Alert status="warning" mb="4" fontSize="sm">
              <AlertIcon />
              <AlertDescription>
                Secrets are not kept in git. Set these in the Environments tab:{' '}
                {source.missingSecrets
                  .map((s) => `${s.secret} (${s.collection}, ${s.env})`)
                  .join(', ')}
              </AlertDescription>
            </Alert>
          )}
          {!source && collectionId && (
            <Text fontSize="sm" mb="4">
              First use Export as Files, commit the files to the repository, and then
              connect. Ids, secrets and results are kept. After that, the collection is
              only changed through the repository.
            </Text>
          )}
          <form id="git-form" onSubmit={handleSubmit}>
            {field('url', 'Repository', 'http://gitlab/group/project.git')}
            {field('branch', 'Branch', 'main')}
            {field(
              'path',
              'Folder',
              'tests/api',
              'The folder that holds collection.json. Empty means the top of the repository.',
            )}
            {field('username', 'Token User Name', 'gitlab+deploy-token-1')}
            {field(
              'token',
              'Token',
              source?.hasToken ? 'Saved. Enter a new one to replace it' : 'gldt-...',
              'A deploy token of this project with the read_repository scope is enough.',
            )}
            {(source || !collectionId) && (
              <FormControl mb="3">
                <FormLabel fontSize="sm" mb="1">
                  Groups that may use the collection
                </FormLabel>
                <GroupsInput
                  groups={form.groups}
                  setGroups={(groups) => setForm({ ...form, groups })}
                />
              </FormControl>
            )}
          </form>
          {source && (
            <Box fontSize="sm" mt="4">
              <Text fontWeight="bold">Sync on every push</Text>
              <Text mb="2">
                In GitLab, add a webhook for push events with this URL and secret token.
              </Text>
              <Box mb="2">
                <Code style={{ overflowWrap: 'anywhere' }}>{webhookUrl}</Code>{' '}
                <Button size="xs" onClick={() => copy(webhookUrl)}>
                  Copy URL
                </Button>
              </Box>
              {webhookSecret ? (
                <Box>
                  <Code style={{ overflowWrap: 'anywhere' }}>{webhookSecret}</Code>{' '}
                  <Button size="xs" onClick={() => copy(webhookSecret)}>
                    Copy Secret
                  </Button>
                  <Text mt="1">Copy it now, it is not shown again.</Text>
                </Box>
              ) : (
                <Button size="xs" onClick={resetSecret} disabled={isBusy}>
                  Create a New Secret
                </Button>
              )}
            </Box>
          )}
        </ModalBody>
        <ModalFooter>
          {source &&
            (isDisconnecting ? (
              <Box mr="auto" fontSize="sm">
                Stop syncing and keep the collection?{' '}
                <Button
                  size="sm"
                  colorScheme="red"
                  onClick={disconnect}
                  disabled={isBusy}
                >
                  Disconnect
                </Button>
              </Box>
            ) : (
              <Button mr="auto" variant="ghost" onClick={() => setIsDisconnecting(true)}>
                Disconnect
              </Button>
            ))}
          {isBusy && <Spinner size="sm" mr="3" />}
          {source && (
            <Button mr="3" onClick={sync} disabled={isBusy}>
              Sync Now
            </Button>
          )}
          <Button
            type="submit"
            form="git-form"
            colorScheme="green"
            disabled={isBusy || !form.url || !form.branch}
          >
            {source ? 'Save' : 'Connect'}
          </Button>
        </ModalFooter>
      </ModalContent>
    </Modal>
  );
};

export default GitModal;
