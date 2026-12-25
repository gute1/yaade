interface GitSource {
  id: number;
  collectionId: number;
  url: string;
  branch: string;
  path: string;
  username: string;
  hasToken: boolean;
  groups: string[];
  lastCommit: string;
  lastSyncAt: number;
  lastError: string;
  missingSecrets: MissingSecret[];
  webhookPath: string;
  // only right after it was created
  webhookSecret?: string;
}

interface MissingSecret {
  collectionId: number;
  collection: string;
  env: string;
  secret: string;
}

interface GitSourceInput {
  url: string;
  branch: string;
  path: string;
  username: string;
  token?: string;
  groups: string[];
  collectionId?: number;
}

export type { GitSourceInput };

export default GitSource;
