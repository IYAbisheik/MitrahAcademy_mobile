import React from 'react';
import { Modal, View, Text, Pressable } from 'react-native';

interface CustomAlertModalProps {
  visible: boolean;
  title: string;
  message: string;
  buttonText?: string;
  onClose: () => void;
}

const CustomAlertModal: React.FC<CustomAlertModalProps> = ({
  visible,
  title,
  message,
  buttonText = 'OK',
  onClose,
}) => {
  return (
    <Modal
      visible={visible}
      transparent
      animationType="fade"
      onRequestClose={onClose}
    >
      <View
        style={{
          flex: 1,
          backgroundColor: 'rgba(0,0,0,0.5)',
          justifyContent: 'center',
          alignItems: 'center',
          padding: 24,
        }}
      >
        <View
          style={{
            width: '100%',
            backgroundColor: '#FFFFFF',
            borderRadius: 16,
            padding: 22,
          }}
        >
          <Text
            style={{
              fontSize: 18,
              fontWeight: '700',
              color: '#172B4D',
              marginBottom: 10,
            }}
          >
            {title}
          </Text>

          <Text
            style={{
              fontSize: 14,
              color: '#626F86',
              lineHeight: 21,
              marginBottom: 22,
            }}
          >
            {message}
          </Text>

          <Pressable
            onPress={onClose}
            style={({ pressed }) => ({
              backgroundColor: pressed ? '#6366F1' : '#4F46E5',
              paddingVertical: 12,
              borderRadius: 8,
              alignItems: 'center',
              borderWidth: 1,
              borderColor: 'transparent',
              elevation: 6,
              shadowColor: '#6366F1',
              shadowOffset: { width: 0, height: 10 },
              shadowOpacity: pressed ? 0.4 : 0.25,
              shadowRadius: 8,
              opacity: pressed ? 0.9 : 1,
            })}
          >
            <Text
              style={{
                color: '#FFFFFF',
                fontSize: 14,
                fontWeight: '600',
              }}
            >
              {buttonText}
            </Text>
          </Pressable>
        </View>
      </View>
    </Modal>
  );
};

export default CustomAlertModal;
