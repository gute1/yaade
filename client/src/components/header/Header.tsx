import { SettingsIcon } from '@chakra-ui/icons';
import {
  Box,
  Heading,
  IconButton,
  Modal,
  ModalContent,
  ModalOverlay,
  Text,
} from '@chakra-ui/react';
import { useDisclosure } from '@chakra-ui/react';
import { useEffect, useState } from 'react';

import { BASE_PATH } from '../../utils';
import Settings from '../settings';
import styles from './Header.module.css';

function Header() {
  const { isOpen, onOpen, onClose } = useDisclosure();
  const [version, setVersion] = useState<string>('');

  useEffect(() => {
    let cancelled = false;
    async function fetchVersion() {
      try {
        const response = await fetch(BASE_PATH + 'api/health');
        if (response.status !== 200) return;
        const health = await response.json();
        // NOTE: "server" is the product version; "version" on this response is
        // the REST contract marker ("v1"), which is not what we want to show.
        if (!cancelled) setVersion(health.server ?? '');
      } catch (e) {
        // NOTE: the version is decorative, so a failure here stays silent
        // rather than firing a toast at every user on every page load.
      }
    }
    fetchVersion();
    return () => {
      cancelled = true;
    };
  }, []);

  return (
    <Box
      className={styles.container}
      bg="headerBg"
      borderBottom="1px"
      borderColor="rgba(128, 128, 128, 0.35)"
    >
      <img className={styles.img} src="yaade-icon.png" alt="yaade icon" />
      <Heading as="h1" size="md" ml="2">
        YAADE
      </Heading>
      {version && (
        <Text fontSize="xs" ml="2" opacity="0.6">
          v{version}
        </Text>
      )}
      <div className={styles.buttons}>
        <IconButton
          aria-label="settings-button"
          icon={<SettingsIcon />}
          onClick={onOpen}
          variant="ghost"
        ></IconButton>
      </div>
      <Modal isOpen={isOpen} onClose={onClose}>
        <ModalOverlay />
        <ModalContent width="" maxWidth="" borderRadius={20} padding={2}>
          <Settings />
        </ModalContent>
      </Modal>
    </Box>
  );
}

export default Header;
