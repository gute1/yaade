import { Button, Heading, Input, Select, Text, useToast, VStack } from '@chakra-ui/react';
import { FunctionComponent, useContext, useEffect, useState } from 'react';

import { BrandingContext } from '../../../context';
import { DEFAULT_TITLE } from '../../../context/BrandingContext';
import { BASE_PATH, errorToast, successToast } from '../../../utils';
import SettingsTab from '../settingsTab';

const MAX_TITLE_LENGTH = 64;

type BrandingSettingsProps = {};

const BrandingSettings: FunctionComponent<BrandingSettingsProps> = () => {
  const { branding, setBranding } = useContext(BrandingContext);
  const [title, setTitle] = useState<string>(branding.title);
  const [logo, setLogo] = useState<string>(branding.logo);
  const [assets, setAssets] = useState<string[]>([]);
  const toast = useToast();

  // The provider fetches branding asynchronously, so seed the inputs again once
  // it arrives - otherwise opening settings early shows empty fields.
  useEffect(() => {
    setTitle(branding.title);
    setLogo(branding.logo);
  }, [branding.title, branding.logo]);

  useEffect(() => {
    let cancelled = false;
    async function fetchAssets() {
      try {
        const response = await fetch(BASE_PATH + 'api/assets');
        if (response.status !== 200) return;
        const result = await response.json();
        if (!cancelled) setAssets(result.assets ?? []);
      } catch (e) {
        // NOTE: only the convenience of the dropdown is lost, so this stays quiet.
        // The stored name still renders below as the current selection.
      }
    }
    fetchAssets();
    return () => {
      cancelled = true;
    };
  }, []);

  async function handleSaveClicked() {
    try {
      const response = await fetch(BASE_PATH + 'api/config/branding_config', {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ title, logo }),
      });
      if (response.status !== 200) {
        const error = await response.json();
        throw Error(error.message ?? 'An unknown error occured');
      }
      setBranding({ title, logo });
      successToast('Branding saved.', toast);
    } catch (e) {
      errorToast(`${e}`, toast, 4000);
    }
  }

  // A logo removed from the volume would otherwise vanish from the dropdown and
  // silently reset the field, so keep the stored name selectable.
  const options = assets.includes(logo) || logo === '' ? assets : [logo, ...assets];

  return (
    <SettingsTab name="Branding">
      <Heading as="h4" size="md" mb="2">
        Title
      </Heading>
      <Text mb="2" fontSize={14}>
        Shown in the header and the browser tab. Leave empty for the default (
        {DEFAULT_TITLE}). Useful for telling several environments apart.
      </Text>
      <Input
        placeholder={DEFAULT_TITLE}
        maxLength={MAX_TITLE_LENGTH}
        value={title}
        onChange={(e) => setTitle(e.target.value)}
        w="100%"
        maxW="400px"
      />

      <Heading as="h4" size="md" mb="2" mt="6">
        Logo
      </Heading>
      <Text mb="2" fontSize={14}>
        Used in the header and as the browser favicon. Leave empty for the default. Files
        placed in the server&apos;s assets directory are listed here.
      </Text>
      <VStack align="start" spacing="2">
        <Select
          value={logo}
          onChange={(e) => setLogo(e.target.value)}
          w="100%"
          maxW="400px"
        >
          <option value="">Default</option>
          {options.map((asset) => (
            <option key={asset} value={asset}>
              {asset}
            </option>
          ))}
        </Select>
        {assets.length === 0 ? (
          <Text fontSize={12} opacity="0.7">
            No images found in the assets directory. Add files to it on the server to
            choose one here.
          </Text>
        ) : null}
      </VStack>

      <Button
        mt="6"
        borderRadius={20}
        colorScheme="green"
        w={150}
        onClick={handleSaveClicked}
      >
        Save
      </Button>
    </SettingsTab>
  );
};

export default BrandingSettings;
