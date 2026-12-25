import { Box } from '@chakra-ui/react';
import { FunctionComponent } from 'react';
import { VscSourceControl } from 'react-icons/vsc';

type GitBannerProps = {
  file: string;
};

const GitBanner: FunctionComponent<GitBannerProps> = ({ file }) => (
  <Box
    display="flex"
    alignItems="center"
    fontSize="sm"
    color="gray.500"
    py="1"
    data-testid="git-banner"
  >
    <VscSourceControl style={{ marginRight: '0.5rem', flexShrink: 0 }} />
    <span>
      From git: <b>{file}</b>. You can try changes here, but they are not saved. To keep
      them, change the file in the repository.
    </span>
  </Box>
);

export default GitBanner;
