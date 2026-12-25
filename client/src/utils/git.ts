import { CollectionGitInfo } from '../model/Collection';

const READ_ONLY_MESSAGE =
  'This collection comes from git and is read-only. Change the files in the repository.';

function gitCollectionFile(git: CollectionGitInfo): string {
  return git.path ? `${git.path}/collection.json` : 'collection.json';
}

export { gitCollectionFile, READ_ONLY_MESSAGE };
